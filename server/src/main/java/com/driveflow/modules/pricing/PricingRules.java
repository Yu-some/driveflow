package com.driveflow.modules.pricing;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.pricing.BookingPricing.Offers;
import com.driveflow.modules.pricing.BookingPricing.Rate;
import com.driveflow.modules.pricing.BookingPricing.Tier;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

/** M03 计价规则。改动只追加新版本，历史版本与已下单快照都不覆盖。 */
@RestController
@RequestMapping("/api/v1/admin/pricing-rules")
public class PricingRules {
    /** 时分费率、宽限与整备参数缺省时沿用首版默认值，旧客户端只传周末系数与档位仍可用。 */
    public record Input(@NotNull BigDecimal weekendRate, @NotNull List<Tier> tiers,
                        BigDecimal hourRate, BigDecimal overdueHourRate,
                        Integer graceMinutes, Integer prepMinutes, BigDecimal prepFee) {
        public Input(BigDecimal weekendRate, List<Tier> tiers) {
            this(weekendRate, tiers, null, null, null, null, null);
        }
    }
    private record Row(long id, int versionNo, BigDecimal weekendRate, String tiers) {}

    private static final BigDecimal MAX_WEEKEND_RATE = new BigDecimal("9.9999");
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("9999.99");

    private final JdbcClient db;
    private final ObjectMapper json;
    private final BookingPricing pricing;

    public PricingRules(JdbcClient db, ObjectMapper json, BookingPricing pricing) {
        this.db = db;
        this.json = json;
        this.pricing = pricing;
    }

    @GetMapping
    public ApiResponse<Offers> current() {
        return ApiResponse.ok(pricing.offers());
    }

    @GetMapping("/versions")
    public ApiResponse<List<Rate>> history() {
        return ApiResponse.ok(pricing.rateHistory());
    }

    @PutMapping
    @Transactional
    public ApiResponse<Offers> publish(@AuthenticationPrincipal UserView actor, @Valid @RequestBody Input input) {
        Rate rate = validated(input);
        var latest = db.sql("""
                SELECT id,version_no,weekend_rate,tiers FROM pricing_version
                ORDER BY version_no DESC LIMIT 1 FOR UPDATE
                """).query(Row.class).optional();
        int version = latest.map(Row::versionNo).orElse(0) + 1;
        try {
            db.sql("""
                    INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id,
                      hour_rate,overdue_hour_rate,grace_minutes,prep_minutes,prep_fee)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """).params(version, rate.weekendRate(), encode(rate.tiers()), Long.valueOf(actor.id()),
                    rate.hourRate(), rate.overdueHourRate(), rate.graceMinutes(), rate.prepMinutes(),
                    rate.prepFee()).update();
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(CONFLICT, "PRICING_VERSION_CONFLICT");
        }
        return ApiResponse.ok(pricing.offers());
    }

    static Rate validated(Input input) {
        BigDecimal weekend = input.weekendRate();
        if (weekend == null || weekend.signum() <= 0 || weekend.compareTo(MAX_WEEKEND_RATE) > 0
                || weekend.scale() > 4) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_RULE");
        }
        if (input.tiers() == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_RULE");
        var days = new HashSet<Integer>();
        var sorted = new ArrayList<Tier>();
        for (Tier tier : input.tiers()) {
            if (tier == null || tier.minDays() < 1 || !days.add(tier.minDays()) || tier.rate() == null
                    || tier.rate().signum() <= 0 || tier.rate().compareTo(BigDecimal.ONE) > 0
                    || tier.rate().scale() > 4) {
                throw new ResponseStatusException(BAD_REQUEST, "INVALID_RULE");
            }
            sorted.add(tier);
        }
        sorted.sort(Comparator.comparingInt(Tier::minDays));
        return new Rate(0, weekend, sorted.toArray(Tier[]::new),
                positive(input.hourRate(), BookingPricing.defaultHourRate()),
                positive(input.overdueHourRate(), BookingPricing.defaultHourRate()),
                minutes(input.graceMinutes(), BookingPricing.defaultGraceMinutes()),
                minutes(input.prepMinutes(), BookingPricing.defaultPrepMinutes()),
                amount(input.prepFee(), BookingPricing.defaultPrepFee()));
    }

    private static BigDecimal positive(BigDecimal value, BigDecimal fallback) {
        BigDecimal result = value == null ? fallback : value;
        if (result.signum() <= 0 || result.compareTo(MAX_AMOUNT) > 0 || result.scale() > 2) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_RULE");
        }
        return result;
    }

    private static BigDecimal amount(BigDecimal value, BigDecimal fallback) {
        BigDecimal result = value == null ? fallback : value;
        if (result.signum() < 0 || result.compareTo(MAX_AMOUNT) > 0 || result.scale() > 2) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_RULE");
        }
        return result;
    }

    private static int minutes(Integer value, int fallback) {
        int result = value == null ? fallback : value;
        if (result < 0 || result > 1440) throw new ResponseStatusException(BAD_REQUEST, "INVALID_RULE");
        return result;
    }

    private String encode(Tier[] tiers) {
        try {
            return json.writeValueAsString(tiers);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("计价规则序列化失败", e);
        }
    }
}
