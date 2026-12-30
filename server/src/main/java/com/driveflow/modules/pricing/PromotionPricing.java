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
    private static final int POINTS_PER_BLOCK = 10_000;
    private static final BigDecimal DISCOUNT_PER_BLOCK = new BigDecimal("10.00");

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

    /**
     * 积分抵扣：每满 10,000 积分抵 10 元，只在租金（扣除长租/套餐/券后，含尾段）范围内使用。
     * 本方法只计算报价，不占用积分；占用与退回由订单事务通过 PointWalletService 完成。
     */
    public static Quote applyPoints(Quote base, int availablePoints) {
        if (base == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_QUOTE");
        if (availablePoints < POINTS_PER_BLOCK) throw new ResponseStatusException(CONFLICT, "POINTS_NOT_ENOUGH");
        BigDecimal rent = new BigDecimal(base.subtotal()).subtract(new BigDecimal(base.discount()))
                .add(sumItems(base.items(), "TAIL_HOURS")).max(BigDecimal.ZERO);
        int blocks = Math.min(availablePoints / POINTS_PER_BLOCK,
                rent.divide(BigDecimal.TEN, 0, RoundingMode.FLOOR).intValue());
        if (blocks <= 0) return base;
        int used = blocks * POINTS_PER_BLOCK;
        BigDecimal discount = DISCOUNT_PER_BLOCK.multiply(BigDecimal.valueOf(blocks)).setScale(2, RoundingMode.HALF_UP);
        List<Item> items = new ArrayList<>(base.items() == null ? List.of() : base.items());
        items.add(new Item("POINTS_DISCOUNT",
                "积分抵扣（" + String.format(Locale.ROOT, "%,d", used) + " 积分）", "1",
                "-" + discount.toPlainString(), "-" + discount.toPlainString()));
        BigDecimal payable = new BigDecimal(base.payable()).subtract(discount).max(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal totalDiscount = new BigDecimal(base.discount()).add(discount).setScale(2, RoundingMode.HALF_UP);
        String fingerprint = digest(base.quoteFingerprint() + "|PTS:" + used + ":" + discount.toPlainString());
        return new Quote(base.ruleVersion(), fingerprint, base.dailyAmounts(), base.subtotal(),
                totalDiscount.toPlainString(), payable.toPlainString(), base.dailyPrice(), base.minDays(), base.rate(),
                base.pickupStoreId(), base.returnStoreId(), base.relocationFee(), items, payable.toPlainString(),
                base.deposit(), base.protectionPlanId(), base.protectionPlan(), base.protectionTerms(),
                base.packageTerms(), used, discount.toPlainString());
    }

    /** 改单/换车沿用已消耗的积分抵扣；抵扣额以新租金为上限，不因改单退回或追加占用积分。 */
    public static Quote retainPoints(Quote original, Quote next) {
        Integer used = original.usedPoints();
        if (used == null || used <= 0) return next;
        BigDecimal saved = original.items() == null ? BigDecimal.ZERO : original.items().stream()
                .filter(item -> "POINTS_DISCOUNT".equals(item.code()))
                .map(item -> new BigDecimal(item.amount()).abs())
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
        BigDecimal rent = new BigDecimal(next.subtotal()).subtract(new BigDecimal(next.discount()))
                .add(sumItems(next.items(), "TAIL_HOURS")).max(BigDecimal.ZERO);
        BigDecimal applied = saved.min(rent).setScale(2, RoundingMode.HALF_UP);
        if (applied.signum() <= 0) {
            return new Quote(next.ruleVersion(), digest(next.quoteFingerprint() + "|PTSKEEP:" + used + ":0.00"),
                    next.dailyAmounts(), next.subtotal(), next.discount(), next.total(), next.dailyPrice(),
                    next.minDays(), next.rate(), next.pickupStoreId(), next.returnStoreId(), next.relocationFee(),
                    next.items(), next.payable(), next.deposit(), next.protectionPlanId(), next.protectionPlan(),
                    next.protectionTerms(), next.packageTerms(), used, "0.00");
        }
        List<Item> items = new ArrayList<>(next.items() == null ? List.of() : next.items());
        Item savedItem = original.items() == null ? null : original.items().stream()
                .filter(item -> "POINTS_DISCOUNT".equals(item.code())).findFirst().orElse(null);
        items.add(new Item("POINTS_DISCOUNT", savedItem == null ? "积分抵扣" : savedItem.label(), "1",
                "-" + applied.toPlainString(), "-" + applied.toPlainString()));
        BigDecimal total = new BigDecimal(next.payable()).subtract(applied).max(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal discount = new BigDecimal(next.discount()).add(applied).setScale(2, RoundingMode.HALF_UP);
        String fingerprint = digest(next.quoteFingerprint() + "|PTSKEEP:" + used + ":" + applied.toPlainString());
        return new Quote(next.ruleVersion(), fingerprint, next.dailyAmounts(), next.subtotal(),
                discount.toPlainString(), total.toPlainString(), next.dailyPrice(), next.minDays(), next.rate(),
                next.pickupStoreId(), next.returnStoreId(), next.relocationFee(), items, total.toPlainString(),
                next.deposit(), next.protectionPlanId(), next.protectionPlan(), next.protectionTerms(),
                next.packageTerms(), used, applied.toPlainString());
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
