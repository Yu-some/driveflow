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
                        String subtotal, String discount, String total, String dailyPrice, int minDays, String rate) {}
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
                    vehicle.dailyPrice().toPlainString(), tier.minDays(), tier.rate().toPlainString());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
