package com.driveflow.modules.order;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderData.*;
import com.driveflow.modules.pricing.BookingPricing;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.workflow.ReservationWorkflow;
import com.driveflow.modules.workflow.ReservationWorkflow.Scope;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class OrderController {
    private final OrderService orders;
    private final OrderExpiry expiry;
    private final ReservationWorkflow workflow;
    private final BookingPricing pricing;

    public OrderController(OrderService orders, OrderExpiry expiry, ReservationWorkflow workflow, BookingPricing pricing) {
        this.pricing = pricing;
        this.orders = orders;
        this.expiry = expiry;
        this.workflow = workflow;
    }

    /**
     * 新预约只支持分时：公开接口只接收 startAt/endAt（带偏移的半小时时刻），
     * 不再接收自然日 startDate/endDate。历史自然日旧单已由 V23 数据迁移删除。
     */
    public record QuoteInput(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                             OffsetDateTime startAt, OffsetDateTime endAt,
                             Long pickupStoreId, Long returnStoreId, Long protectionPlanId,
                             @Size(max = 32) String couponCode, @Size(max = 24) String packageCode,
                             boolean usePoints) {}

    public record BookingInput(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String vehicleId,
                               OffsetDateTime startAt, OffsetDateTime endAt,
                               @NotBlank String quoteFingerprint, Long pickupStoreId, Long returnStoreId,
                               Long protectionPlanId, @Size(max = 32) String couponCode,
                               @Size(max = 24) String packageCode, boolean usePoints) {}

    private static void requireTimed(OffsetDateTime startAt, OffsetDateTime endAt) {
        if (startAt == null || endAt == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_TIME_RANGE");
        }
    }

    @GetMapping("/offers")
    public ApiResponse<BookingPricing.Offers> offers() {
        return ApiResponse.ok(pricing.offers());
    }

    @PostMapping("/quotes")
    public ApiResponse<?> quote(@AuthenticationPrincipal UserView actor, @Valid @RequestBody QuoteInput input) {
        Long userId = actor != null && "USER".equals(actor.role()) ? Long.valueOf(actor.id()) : null;
        requireTimed(input.startAt(), input.endAt());
        Dates dates = new Dates(input.vehicleId(), null, null, input.startAt(), input.endAt(),
                input.pickupStoreId(), input.returnStoreId(), input.protectionPlanId(),
                input.couponCode(), input.packageCode(), input.usePoints());
        return ApiResponse.ok(orders.quote(dates, userId));
    }

    @ExceptionHandler(OrderService.PriceChanged.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<?> changed(OrderService.PriceChanged ex) {
        return new ApiResponse<>("PRICE_CHANGED", "报价已更新，请重新确认", ex.quote, MDC.get("requestId"));
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Order> book(@AuthenticationPrincipal UserView actor,
                                   @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody BookingInput input) {
        requireTimed(input.startAt(), input.endAt());
        Booking booking = new Booking(input.vehicleId(), null, null, input.startAt(), input.endAt(),
                input.quoteFingerprint(), input.pickupStoreId(), input.returnStoreId(),
                input.protectionPlanId(), input.couponCode(), input.packageCode(), input.usePoints());
        return ApiResponse.ok(orders.book(actor, key, booking));
    }

    @GetMapping({"/orders", "/{admin:admin}/orders"})
    public ApiResponse<Page<Order>> list(@AuthenticationPrincipal UserView actor,
            @RequestParam Map<String, String> params,
            @PathVariable(required = false) String admin, @RequestParam(required = false) OrderStatus status,
            @RequestParam(required = false) String orderNo,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        if (!Set.of("status", "orderNo", "page", "size").containsAll(params.keySet())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_FILTER");
        }
        expiry.scan(admin == null ? Long.valueOf(actor.id()) : null, null);
        return ApiResponse.ok(orders.list(actor, admin != null, status, orderNo, page, size));
    }

    @GetMapping({"/orders/{id}", "/{admin:admin}/orders/{id}"})
    public ApiResponse<Order> detail(@AuthenticationPrincipal UserView actor,
            @PathVariable(required = false) String admin, @PathVariable long id) {
        expiry.scan(admin == null ? Long.valueOf(actor.id()) : null, id);
        return ApiResponse.ok(orders.detail(id, actor, admin != null));
    }

    @PostMapping({"/orders/{id}/cancel", "/{admin:admin}/orders/{id}/cancel"})
    public ApiResponse<Order> cancel(@AuthenticationPrincipal UserView actor, @PathVariable long id,
            @PathVariable(required = false) String admin, @RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody Cancellation input) {
        return ApiResponse.ok(orders.cancel(id, actor, admin != null, key, input));
    }

    /** 用户申请提前还车退款：在租登记，归还后待结算时立即重算；结算时按待退差额原路模拟退款。 */
    @PostMapping("/orders/{id}/early-return-refund")
    public ApiResponse<EarlyReturnRefund> earlyReturnRefund(@AuthenticationPrincipal UserView actor,
                                                             @PathVariable long id,
                                                             @RequestHeader("Idempotency-Key") UUID key) {
        return ApiResponse.ok(orders.earlyReturnRefund(actor, id, key));
    }

    @PostMapping("/admin/orders/{id}/decision")
    public ApiResponse<Order> decide(@AuthenticationPrincipal UserView actor, @PathVariable long id,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Review input) {
        return ApiResponse.ok(orders.decide(id, actor, key, input));
    }

    @GetMapping("/admin/tasks")
    public ApiResponse<?> tasks(@AuthenticationPrincipal UserView actor,
            @RequestParam(defaultValue = "PENDING") Scope scope,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        expiry.scan();
        return ApiResponse.ok(workflow.page(scope, page, size, actor.storeId()));
    }

    @GetMapping("/admin/orders/{id}/process")
    public ApiResponse<?> process(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        expiry.scan(null, id);
        return ApiResponse.ok(workflow.process(orders.requireVisible(id, actor, true)));
    }
}
