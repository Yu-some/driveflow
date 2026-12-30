package com.driveflow.modules.pricing;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.pricing.BookingPricing.Quote;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.service.CouponWalletService;
import com.driveflow.modules.user.service.PointWalletService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.FORBIDDEN;

/**
 * B 自己的试算入口，支持选择保障方案。
 * A 的 POST /quotes 暂时只接自然日与路线参数，等他按协作约定透传方案编号后可以合并到同一响应。
 */
@RestController
@RequestMapping("/api/v1/pricing")
public class PricingQuotes {
    /** 二选一：旧的自然日 startDate/endDate，或带偏移的 startAt/endAt（半小时边界）。 */
    public record Preview(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                          LocalDate startDate, LocalDate endDate,
                          OffsetDateTime startAt, OffsetDateTime endAt,
                          Long pickupStoreId, Long returnStoreId, Long protectionPlanId, String packageCode,
                          String couponCode, boolean usePoints) {}

    /**
     * B 的改单/续租试算入口，供 A 的订单变更接口复用前先行验证。
     * original 是订单保存的成交快照；MODIFY 传 newStartAt/newEndAt，EXTEND 传 originalEndAt/newEndAt。
     */
    public record ChangePreview(@NotNull @Pattern(regexp = "MODIFY|EXTEND") String kind,
                                @NotNull @Valid BookingPricing.Quote original,
                                @NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                                OffsetDateTime originalEndAt,
                                OffsetDateTime newStartAt, @NotNull OffsetDateTime newEndAt,
                                Long returnStoreId, Long protectionPlanId) {}

    private final BookingPricing pricing;
    private final PromotionPricing promotions;
    private final Availability availability;
    private final CouponWalletService coupons;
    private final PointWalletService points;

    public PricingQuotes(BookingPricing pricing, PromotionPricing promotions, Availability availability,
                         CouponWalletService coupons, PointWalletService points) {
        this.pricing = pricing;
        this.promotions = promotions;
        this.availability = availability;
        this.coupons = coupons;
        this.points = points;
    }

    @PostMapping("/quotes")
    @Transactional
    public ApiResponse<BookingPricing.Quote> quote(@AuthenticationPrincipal UserView actor,
                                                   @Valid @RequestBody Preview input) {
        var vehicle = pricing.lockVehicle(Long.parseLong(input.vehicleId()));
        Long userId = actor == null ? null : Long.valueOf(actor.id());
        boolean dated = input.startDate() != null || input.endDate() != null;
        boolean timed = input.startAt() != null || input.endAt() != null;
        if (dated == timed) throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        if (dated) {
            availability.validate(input.startDate(), input.endDate());
            Quote quote = pricing.route(vehicle, input.startDate(), input.endDate(),
                    input.pickupStoreId(), input.returnStoreId(), input.protectionPlanId(), userId).quote();
            return ApiResponse.ok(applyPromotions(quote, input, actor));
        }
        OffsetDateTime now = availability.localTime().atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime();
        if (input.startAt().isBefore(now)) throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        Quote quote = pricing.route(vehicle, input.startAt(), input.endAt(),
                input.pickupStoreId(), input.returnStoreId(), input.protectionPlanId(), userId).quote();
        return ApiResponse.ok(applyPromotions(quote, input, actor));
    }

    /** 套餐与券同算：券码必须来自 C 的本人可用券白名单，B 不信任客户端自行传入的任意券。 */
    private Quote applyPromotions(Quote base, Preview input, UserView actor) {
        String couponCode = input.couponCode();
        List<String> eligible = couponCode == null || couponCode.isBlank()
                ? List.of() : coupons.eligibleCouponCodes(actor);
        Quote quote = promotions.apply(base, input.packageCode(), eligible, couponCode);
        if (!input.usePoints()) return quote;
        if (actor == null || !"USER".equals(actor.role())) {
            throw new ResponseStatusException(FORBIDDEN, "POINTS_NOT_ELIGIBLE");
        }
        return PromotionPricing.applyPoints(quote, points.available(Long.parseLong(actor.id())));
    }

    @PostMapping("/change-quotes")
    @Transactional
    public ApiResponse<BookingPricing.ChangeQuote> change(@AuthenticationPrincipal UserView actor,
                                                          @Valid @RequestBody ChangePreview input) {
        var vehicle = pricing.lockVehicle(Long.parseLong(input.vehicleId()));
        Long userId = actor == null ? null : Long.valueOf(actor.id());
        if ("MODIFY".equals(input.kind())) {
            if (input.newStartAt() == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
            return ApiResponse.ok(pricing.modify(input.original(), vehicle, input.newStartAt(), input.newEndAt(),
                    input.returnStoreId(), input.protectionPlanId(), userId));
        }
        if (input.originalEndAt() == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        return ApiResponse.ok(pricing.extend(input.original(), vehicle, input.originalEndAt(), input.newEndAt()));
    }
}
