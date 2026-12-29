package com.driveflow.modules.pricing;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.pricing.PromotionPricing.CouponRule;
import com.driveflow.modules.pricing.PromotionPricing.RentalPackage;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/** B5 套餐与优惠规则配置。规则是演示参数，可停用后重新发布；历史订单已保存的 items 不随规则变化。 */
@RestController
@RequestMapping("/api/v1")
public class Promotions {
    public record Catalog(List<RentalPackage> packages, List<CouponRule> coupons) {}
    public record PackageInput(@NotBlank @Pattern(regexp = "[A-Z0-9_]{2,24}") String code,
                               @NotBlank @Size(max = 60) String name,
                               @NotNull @Min(1) @Max(90) Integer minDays,
                               @NotNull @DecimalMin(value = "0.0001") @DecimalMax(value = "1.0000")
                               @Digits(integer = 1, fraction = 4) BigDecimal discountRate,
                               @Min(0) @Max(1000) Integer stackOrder, Boolean active) {}
    public record CouponInput(@NotBlank @Pattern(regexp = "[A-Z0-9_]{2,32}") String code,
                              @NotBlank @Size(max = 60) String name,
                              @NotNull @Pattern(regexp = "AMOUNT|RATE") String kind,
                              @NotNull @DecimalMin(value = "0.0001") @DecimalMax(value = "999999.9900")
                              @Digits(integer = 6, fraction = 4) BigDecimal value,
                              @DecimalMin("0") @Digits(integer = 10, fraction = 2) BigDecimal minSpend,
                              @DecimalMin("0") @Digits(integer = 10, fraction = 2) BigDecimal maxDiscount,
                              @Min(0) @Max(1000) Integer stackOrder, Boolean active,
                              LocalDateTime validFrom, LocalDateTime validUntil) {}

    private final JdbcClient db;
    private final PromotionPricing pricing;

    public Promotions(JdbcClient db, PromotionPricing pricing) {
        this.db = db;
        this.pricing = pricing;
    }

    @GetMapping("/promotions")
    public ApiResponse<Catalog> publicCatalog() {
        return ApiResponse.ok(new Catalog(pricing.activePackages(), pricing.activeCoupons()));
    }

    @GetMapping("/admin/promotions")
    public ApiResponse<Catalog> adminCatalog() {
        var packages = db.sql("""
                SELECT id,code,name,min_days,discount_rate,stack_order,active FROM rental_package
                ORDER BY stack_order,id
                """).query(RentalPackage.class).list();
        var coupons = db.sql("""
                SELECT id,code,name,kind,value,min_spend,max_discount,stack_order,active,valid_from,valid_until
                FROM coupon_rule ORDER BY stack_order,id
                """).query(CouponRule.class).list();
        return ApiResponse.ok(new Catalog(packages, coupons));
    }

    @PutMapping("/admin/promotions/packages")
    @Transactional
    public ApiResponse<RentalPackage> savePackage(@Valid @RequestBody PackageInput input) {
        db.sql("""
                INSERT INTO rental_package(code,name,min_days,discount_rate,stack_order,active)
                VALUES(?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE name=VALUES(name),min_days=VALUES(min_days),
                    discount_rate=VALUES(discount_rate),stack_order=VALUES(stack_order),active=VALUES(active)
                """).params(input.code(), input.name().trim(), input.minDays(), input.discountRate(),
                input.stackOrder() == null ? 10 : input.stackOrder(),
                input.active() == null ? true : input.active()).update();
        return ApiResponse.ok(db.sql("""
                SELECT id,code,name,min_days,discount_rate,stack_order,active FROM rental_package WHERE code=?
                """).param(input.code()).query(RentalPackage.class).single());
    }

    @PutMapping("/admin/promotions/coupons")
    @Transactional
    public ApiResponse<CouponRule> saveCoupon(@Valid @RequestBody CouponInput input) {
        if ("RATE".equals(input.kind()) && input.value().compareTo(BigDecimal.ONE) > 0)
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_COUPON_RULE");
        if (input.validFrom() != null && input.validUntil() != null
                && !input.validUntil().isAfter(input.validFrom()))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_COUPON_RULE");
        BigDecimal minSpend = input.minSpend() == null ? BigDecimal.ZERO.setScale(2) : input.minSpend();
        db.sql("""
                INSERT INTO coupon_rule(code,name,kind,value,min_spend,max_discount,stack_order,active,valid_from,valid_until)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE name=VALUES(name),kind=VALUES(kind),value=VALUES(value),
                    min_spend=VALUES(min_spend),max_discount=VALUES(max_discount),stack_order=VALUES(stack_order),
                    active=VALUES(active),valid_from=VALUES(valid_from),valid_until=VALUES(valid_until)
                """).params(input.code(), input.name().trim(), input.kind(), input.value(), minSpend,
                input.maxDiscount(), input.stackOrder() == null ? 30 : input.stackOrder(),
                input.active() == null ? true : input.active(), input.validFrom(), input.validUntil()).update();
        return ApiResponse.ok(db.sql("""
                SELECT id,code,name,kind,value,min_spend,max_discount,stack_order,active,valid_from,valid_until
                FROM coupon_rule WHERE code=?
                """).param(input.code()).query(CouponRule.class).single());
    }
}
