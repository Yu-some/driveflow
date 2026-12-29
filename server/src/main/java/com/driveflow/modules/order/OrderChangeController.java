package com.driveflow.modules.order;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderData.Page;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.workflow.ReservationWorkflow.Scope;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** T17 改单、续租与故障换车的订单入口（交车前改单、在租续租、同店同级或升级换车）。 */
@RestController
@RequestMapping("/api/v1")
public class OrderChangeController {
    private final OrderChanges changes;

    public OrderChangeController(OrderChanges changes) {
        this.changes = changes;
    }

    @GetMapping("/admin/orders/change-tasks")
    public ApiResponse<Page<OrderChanges.Task>> tasks(@AuthenticationPrincipal UserView actor,
            @RequestParam OrderChanges.Kind kind, @RequestParam(defaultValue = "PENDING") Scope scope,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1_000_000) int page,
            @RequestParam(defaultValue = "10") @Min(1) @Max(100) int size) {
        return ApiResponse.ok(changes.tasks(actor, kind, scope, page, size));
    }

    @PostMapping("/orders/{id}/change-quotes")
    public ApiResponse<OrderChanges.QuoteView> quote(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                     @RequestBody OrderChanges.QuoteInput input) {
        return ApiResponse.ok(changes.quote(actor, id, input));
    }

    @PostMapping("/orders/{id}/changes")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OrderChanges.ChangeView> submit(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                       @RequestHeader("Idempotency-Key") UUID key,
                                                       @RequestBody OrderChanges.SubmitInput input) {
        return ApiResponse.ok(changes.submit(actor, id, key, input));
    }

    @PostMapping("/orders/{id}/changes/{changeId}/confirm")
    public ApiResponse<OrderChanges.ChangeView> confirm(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                         @PathVariable long changeId,
                                                         @RequestHeader("Idempotency-Key") UUID key) {
        return ApiResponse.ok(changes.confirmSwap(actor, id, changeId, key));
    }

    @PostMapping("/orders/{id}/changes/{changeId}/reject-swap")
    public ApiResponse<OrderChanges.ChangeView> rejectSwap(@AuthenticationPrincipal UserView actor, @PathVariable long id,
            @PathVariable long changeId, @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody OrderChanges.SwapClosure input) {
        return ApiResponse.ok(changes.closeSwap(actor, id, changeId, key, input, false));
    }

    @PostMapping("/admin/orders/{id}/changes/{changeId}/withdraw-swap")
    public ApiResponse<OrderChanges.ChangeView> withdrawSwap(@AuthenticationPrincipal UserView actor, @PathVariable long id,
            @PathVariable long changeId, @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody OrderChanges.SwapClosure input) {
        return ApiResponse.ok(changes.closeSwap(actor, id, changeId, key, input, true));
    }

    @PostMapping("/admin/orders/{id}/changes")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OrderChanges.ChangeView> proposeSwap(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                             @RequestHeader("Idempotency-Key") UUID key,
                                                             @RequestBody OrderChanges.SwapInput input) {
        return ApiResponse.ok(changes.proposeSwap(actor, id, key, input));
    }

    @GetMapping("/admin/orders/{id}/swap-candidates")
    public ApiResponse<List<OrderChanges.SwapCandidate>> swapCandidates(@AuthenticationPrincipal UserView actor,
                                                                       @PathVariable long id) {
        return ApiResponse.ok(changes.swapCandidates(actor, id));
    }

    @PostMapping("/admin/orders/{id}/changes/{changeId}/decision")
    public ApiResponse<OrderChanges.ChangeView> decide(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                        @PathVariable long changeId,
                                                        @RequestHeader("Idempotency-Key") UUID key,
                                                        @RequestBody OrderChanges.Review input) {
        return ApiResponse.ok(changes.decide(actor, id, changeId, key, input));
    }

    @GetMapping({"/orders/{id}/changes", "/admin/orders/{id}/changes"})
    public ApiResponse<List<OrderChanges.ChangeView>> list(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        return ApiResponse.ok(changes.list(actor, id));
    }
}
