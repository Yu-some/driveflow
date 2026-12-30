package com.driveflow.modules.pricing;

import com.driveflow.modules.pricing.BookingPricing.Item;
import com.driveflow.modules.pricing.BookingPricing.PackageTerms;
import com.driveflow.modules.pricing.BookingPricing.Quote;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

/**
 * B5 优惠引擎：套餐折扣在长租档位折扣之后、优惠券之前叠加，所有减免按分四舍五入并逐项列入 items。
 * 用户券资格由 C 提供，A 在下单事务内确认占用及核销；本服务只负责可复算的金额与指纹，不直接写订单或用户券。
 */
@Service
public class PromotionPricing {
    public record RentalPackage(long id, String code, String name, int minDays, BigDecimal discountRate,
                                int stackOrder, boolean active) {}
    public record CouponRule(long id, String code, String name, String kind, BigDecimal value, BigDecimal minSpend,
                             BigDecimal maxDiscount, int stackOrder, boolean active, LocalDateTime validFrom,
                             LocalDateTime validUntil) {}

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private final JdbcClient db;
    private final Clock clock;

    public PromotionPricing(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public List<RentalPackage> activePackages() {
        return db.sql("""
                SELECT id,code,name,min_days,discount_rate,stack_order,active FROM rental_package
                WHERE active=TRUE ORDER BY stack_order,min_days,id
                """).query(RentalPackage.class).list();
    }

    public List<CouponRule> activeCoupons() {
        return db.sql("""
                SELECT id,code,name,kind,value,min_spend,max_discount,stack_order,active,valid_from,valid_until
                FROM coupon_rule WHERE active=TRUE ORDER BY stack_order,id
                """).query(CouponRule.class).list();
    }

    /** 只应用用户选中的套餐；未选或编码无效时不改价。 */
    public Quote applyPackage(Quote base, String packageCode) {
        return apply(base, packageCode, List.of(), null);
    }

    /**
     * 供试算入口一次应用套餐与一张优惠券：无套餐且无券时原样返回，不改变原报价指纹；
     * eligibleCouponCodes 必须来自 C 的 CouponWalletService（本人 AVAILABLE 且有效的券码）。
     */
    public Quote apply(Quote base, String packageCode, Collection<String> eligibleCouponCodes, String couponCode) {
        boolean noPackage = packageCode == null || packageCode.isBlank();
        boolean noCoupon = couponCode == null || couponCode.isBlank();
        if (noPackage && noCoupon) return base;
        return apply(base, activePackages(), activeCoupons(), packageCode, eligibleCouponCodes, couponCode, now());
    }

    public void lockPackage(String code) {
        if (code != null && !code.isBlank()) {
            db.sql("SELECT id FROM rental_package WHERE code=? FOR SHARE").param(code).query(Long.class).optional();
        }
    }

    public Quote applyForOrder(Quote base, String packageCode, Collection<String> eligibleCouponCodes, String couponCode) {
        String code = couponCode == null || couponCode.isBlank() ? null : couponCode.strip();
        Quote quote = apply(base, packageCode, eligibleCouponCodes, code);
        if (code != null && quote.items().stream().noneMatch(item -> "COUPON_DISCOUNT".equals(item.code()))) {
            throw new ResponseStatusException(CONFLICT, "COUPON_THRESHOLD");
        }
        return quote;
    }

    /** 改单与换车沿用成交套餐条件与券抵扣。续租只为新增时段计费。 */
    public Quote retainPromotions(Quote original, Quote next, String couponCode) {
        PackageTerms terms = original.packageTerms();
        if (terms != null) {
            if (next.dailyAmounts().size() < terms.minDays()) {
                throw new ResponseStatusException(CONFLICT, "CHANGE_PACKAGE_NOT_ELIGIBLE");
            }
            var booked = new RentalPackage(0, terms.code(), terms.name(), terms.minDays(), terms.discountRate(), 0, true);
            next = apply(next, List.of(booked), List.of(), terms.code(), List.of(), null, now());
        }
        if (couponCode == null) return next;
        Item coupon = original.items().stream().filter(item -> "COUPON_DISCOUNT".equals(item.code())).findFirst()
                .orElseThrow(() -> new IllegalStateException("订单优惠券快照缺失"));
        BigDecimal saving = new BigDecimal(coupon.amount()).negate();
        BigDecimal discount = new BigDecimal(next.discount());
        BigDecimal rent = new BigDecimal(next.subtotal()).subtract(discount).add(sumItems(next.items(), "TAIL_HOURS"));
        if (rent.compareTo(saving) < 0) {
            throw new ResponseStatusException(CONFLICT, "CHANGE_COUPON_EXCEEDS_RENT");
        }
        String total = new BigDecimal(next.total()).subtract(saving).toPlainString();
        var items = new ArrayList<>(next.items());
        items.add(coupon);
        String fingerprint = digest(next.quoteFingerprint() + "|CPN:" + couponCode + ":" + saving.toPlainString());
        return new Quote(next.ruleVersion(), fingerprint, next.dailyAmounts(), next.subtotal(),
                discount.add(saving).toPlainString(), total, next.dailyPrice(), next.minDays(), next.rate(),
                next.pickupStoreId(), next.returnStoreId(), next.relocationFee(), items, total, next.deposit(),
                next.protectionPlanId(), next.protectionPlan(), next.protectionTerms(), next.packageTerms());
    }

    /**
     * 计算套餐与优惠券后的新报价。eligibleCouponCodes 必须来自 C 校验后的本人可用券；
     * 不在白名单中的券码按无效券处理，客户端不能自行扩权。
     */
    public Quote apply(Quote base, List<RentalPackage> packages, List<CouponRule> coupons, String packageCode,
                       Collection<String> eligibleCouponCodes, String couponCode, OffsetDateTime now) {
        return apply(base, packages, coupons, packageCode, eligibleCouponCodes, couponCode,
                now.atZoneSameInstant(BEIJING).toLocalDateTime());
    }

    public Quote apply(Quote base, List<RentalPackage> packages, List<CouponRule> coupons, String packageCode,
                       Collection<String> eligibleCouponCodes, String couponCode, LocalDateTime now) {
        if (base == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_QUOTE");
        int fullDays = base.dailyAmounts() == null ? 0 : base.dailyAmounts().size();
        BigDecimal subtotal = new BigDecimal(base.subtotal());
        BigDecimal tierDiscount = new BigDecimal(base.discount());
        BigDecimal rentAfterTier = subtotal.subtract(tierDiscount);
        List<Item> items = new ArrayList<>(base.items() == null ? List.of() : base.items());
        List<String> applied = new ArrayList<>();

        BigDecimal packageDiscount = BigDecimal.ZERO.setScale(2);
        PackageTerms terms = null;
        if (packageCode != null && !packageCode.isBlank()) {
            RentalPackage chosen = packages.stream().filter(p -> p.active() && p.code().equals(packageCode))
                    .findFirst().orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_PACKAGE"));
            if (fullDays < chosen.minDays()) {
                throw new ResponseStatusException(CONFLICT, "PACKAGE_NOT_ELIGIBLE");
            }
            terms = new PackageTerms(chosen.code(), chosen.name(), chosen.minDays(), chosen.discountRate());
            packageDiscount = rentAfterTier.multiply(BigDecimal.ONE.subtract(chosen.discountRate()))
                    .setScale(2, RoundingMode.HALF_UP);
            applied.add("PKG:" + chosen.code() + ":" + chosen.minDays() + ":" + chosen.discountRate().toPlainString()
                    + ":" + packageDiscount.toPlainString());
            if (packageDiscount.signum() > 0) {
                String fold = chosen.discountRate().multiply(BigDecimal.TEN).stripTrailingZeros().toPlainString();
                items.add(new Item("PACKAGE_DISCOUNT", chosen.name() + "（满 " + chosen.minDays() + " 个完整日 "
                        + fold + " 折）", "1", "-" + packageDiscount.toPlainString(),
                        "-" + packageDiscount.toPlainString()));
            }
        }

        BigDecimal rentBase = rentAfterTier.subtract(packageDiscount);
        BigDecimal tail = sumItems(items, "TAIL_HOURS");
        BigDecimal couponBase = rentBase.add(tail).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal couponDiscount = BigDecimal.ZERO.setScale(2);
        if (couponCode != null && !couponCode.isBlank()) {
            if (eligibleCouponCodes == null || !eligibleCouponCodes.contains(couponCode)) {
                throw new ResponseStatusException(BAD_REQUEST, "COUPON_NOT_ELIGIBLE");
            }
            CouponRule coupon = coupons.stream().filter(c -> c.active() && c.code().equals(couponCode))
                    .findFirst().orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_COUPON"));
            if ((coupon.validFrom() != null && now.isBefore(coupon.validFrom()))
                    || (coupon.validUntil() != null && !now.isBefore(coupon.validUntil()))) {
                throw new ResponseStatusException(CONFLICT, "COUPON_EXPIRED");
            }
            if (couponBase.compareTo(coupon.minSpend()) < 0) {
                throw new ResponseStatusException(CONFLICT, "COUPON_THRESHOLD");
            }
            if ("AMOUNT".equals(coupon.kind())) {
                couponDiscount = coupon.value().min(couponBase);
            } else if ("RATE".equals(coupon.kind())) {
                couponDiscount = couponBase.multiply(BigDecimal.ONE.subtract(coupon.value()))
                        .setScale(2, RoundingMode.HALF_UP);
                if (coupon.maxDiscount() != null) couponDiscount = couponDiscount.min(coupon.maxDiscount());
                couponDiscount = couponDiscount.min(couponBase);
            } else {
                throw new ResponseStatusException(BAD_REQUEST, "INVALID_COUPON");
            }
            couponDiscount = couponDiscount.setScale(2, RoundingMode.HALF_UP);
            if (couponDiscount.signum() > 0) {
                items.add(new Item("COUPON_DISCOUNT", "优惠券 · " + coupon.name(), "1",
                        "-" + couponDiscount.toPlainString(), "-" + couponDiscount.toPlainString()));
                applied.add("CPN:" + coupon.code() + ":" + couponDiscount.toPlainString());
            }
        }

        BigDecimal payable = new BigDecimal(base.payable()).subtract(packageDiscount).subtract(couponDiscount)
                .setScale(2, RoundingMode.HALF_UP);
        if (payable.signum() < 0) payable = BigDecimal.ZERO.setScale(2);
        BigDecimal totalDiscount = tierDiscount.add(packageDiscount).add(couponDiscount).setScale(2);
        String material = base.quoteFingerprint() + "|" + String.join(",", applied) + "|" + payable.toPlainString();
        return new Quote(base.ruleVersion(), digest(material), base.dailyAmounts(), base.subtotal(),
                totalDiscount.toPlainString(), payable.toPlainString(), base.dailyPrice(), base.minDays(), base.rate(),
                base.pickupStoreId(), base.returnStoreId(), base.relocationFee(), items, payable.toPlainString(),
                base.deposit(), base.protectionPlanId(), base.protectionPlan(), base.protectionTerms(), terms);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock).atZoneSameInstant(BEIJING).toOffsetDateTime();
    }

    private static BigDecimal sumItems(List<Item> items, String code) {
        return items.stream().filter(i -> i.code().equals(code)).map(i -> new BigDecimal(i.amount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static String digest(String material) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
