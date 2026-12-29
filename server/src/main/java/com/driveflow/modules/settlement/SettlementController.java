package com.driveflow.modules.settlement;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderData.Order;
import com.driveflow.modules.user.entity.Account.UserView;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class SettlementController {
    private final SettlementService settlements;

    public SettlementController(SettlementService settlements) {
        this.settlements = settlements;
    }

    /** 结算演练选项：正常流程模拟退款或解押失败，留下 FAILED 流水供原流水重试。 */
    public record Options(Boolean simulateRefundFailure, Boolean simulateReleaseFailure) {}

    @PostMapping("/admin/orders/{id}/settle")
    public ApiResponse<Order> settle(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                     @RequestHeader("Idempotency-Key") UUID key,
                                     @RequestBody(required = false) Options options) {
        boolean refundFail = options != null && Boolean.TRUE.equals(options.simulateRefundFailure());
        boolean releaseFail = options != null && Boolean.TRUE.equals(options.simulateReleaseFailure());
        return ApiResponse.ok(settlements.settle(actor, id, key, refundFail, releaseFail));
    }
}
