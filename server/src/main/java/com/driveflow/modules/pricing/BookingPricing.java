package com.driveflow.modules.pricing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.*;

import static org.springframework.http.HttpStatus.CONFLICT;

/** B 维护的试算和下单复算入口。调用方在同一事务内先锁定车辆。 */
@Service
public class BookingPricing {
    public record Vehicle(long id, String plateNo, String brand, String model, BigDecimal dailyPrice, String status) {}
    public record Tier(int minDays, BigDecimal rate) {}
    public record Offers(int versionNo, BigDecimal weekendRate, Tier[] tiers) {}
    public record Quote(String ruleVersion, String quoteFingerprint, List<String> dailyAmounts,
                        String subtotal, String discount, String total, String dailyPrice, int minDays, String rate,
                        Long pickupStoreId, Long returnStoreId, String relocationFee) {}
    public record Priced(long pricingId, Quote quote) {}
    private record Version(long id, int versionNo, BigDecimal weekendRate, String tiers) {}

    private final JdbcClient db;
    private final ObjectMapper json;

    public BookingPricing(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Vehicle lockVehicle(long id) {
        return db.sql("SELECT id,plate_no,brand,model,daily_price,status FROM vehicle WHERE id=? FOR UPDATE")
                .param(id).query(Vehicle.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Priced price(Vehicle vehicle, LocalDate start, LocalDate end) {
        if (!"LISTED".equals(vehicle.status())) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        var version = latest(true);
        return new Priced(version.id(), calculate(vehicle, start, end, version.versionNo(), version.weekendRate(), tiers(version)));
    }

    public record Fees(BigDecimal localFee, BigDecimal remoteFee) {}

    public Fees fees() {
        return db.sql("SELECT local_fee,remote_fee FROM relocation_fee_rule ORDER BY id DESC LIMIT 1")
                .query(Fees.class).single();
    }

    public BigDecimal fee(long pickup, long destination) {
        boolean local = db.sql("SELECT a.city=b.city FROM store a JOIN store b ON b.id=? WHERE a.id=?")
                .params(destination, pickup).query(Boolean.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STORE"));
        if (pickup == destination) return new BigDecimal("0.00");
        Fees rule = fees();
        return local ? rule.localFee() : rule.remoteFee();
    }

    public long location(long vehicleId) {
        return db.sql("SELECT current_store_id FROM vehicle WHERE id=?").param(vehicleId).query(Long.class).single();
    }

    public Priced route(Vehicle vehicle, LocalDate start, LocalDate end, Long pickup, Long destination) {
        long current = location(vehicle.id());
        if (pickup != null && current != pickup) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long target = destination == null ? current : destination;
        BigDecimal amount = fee(current, target);
        Priced base = price(vehicle, start, end);
        Quote q = base.quote();
        String fingerprint = q.quoteFingerprint() + "-" + current + "-" + target + "-" + amount;
        return new Priced(base.pricingId(), new Quote(q.ruleVersion(), fingerprint, q.dailyAmounts(),
                q.subtotal(), q.discount(), new BigDecimal(q.total()).add(amount).toPlainString(), q.dailyPrice(),
                q.minDays(), q.rate(), current, target, amount.toPlainString()));
    }

    public Offers offers() {
        var version = latest(false);
        return new Offers(version.versionNo(), version.weekendRate(), tiers(version));
    }

    private Version latest(boolean lock) {
        return db.sql("""
                SELECT id,version_no,weekend_rate,tiers FROM pricing_version
                ORDER BY version_no DESC LIMIT 1
                """ + (lock ? " FOR SHARE" : "")).query(Version.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "PRICING_UNAVAILABLE"));
    }

    private Tier[] tiers(Version version) {
        try {
            return json.readValue(version.tiers(), Tier[].class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("计价规则格式有误", e);
        }
    }

    static Quote calculate(Vehicle vehicle, LocalDate start, LocalDate end, int version, BigDecimal weekend, Tier[] tiers) {
        var amounts = start.datesUntil(end)
                .map(day -> vehicle.dailyPrice().multiply(day.getDayOfWeek().getValue() >= 6 ? weekend : BigDecimal.ONE)
                        .setScale(2, RoundingMode.HALF_UP)).toList();
        var tier = Arrays.stream(tiers).filter(t -> t.minDays() <= amounts.size())
                .max(Comparator.comparingInt(Tier::minDays)).orElse(new Tier(0, BigDecimal.ONE));
        var subtotal = amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        var total = subtotal.multiply(tier.rate()).setScale(2, RoundingMode.HALF_UP);
        var daily = amounts.stream().map(BigDecimal::toPlainString).toList();
        String material = List.of(vehicle.id(), start, end, vehicle.dailyPrice(), version, daily, tier, total).toString();
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return new Quote(String.valueOf(version), HexFormat.of().formatHex(digest), daily,
                    subtotal.toPlainString(), subtotal.subtract(total).toPlainString(), total.toPlainString(),
                    vehicle.dailyPrice().toPlainString(), tier.minDays(), tier.rate().toPlainString(), null, null, "0.00");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
