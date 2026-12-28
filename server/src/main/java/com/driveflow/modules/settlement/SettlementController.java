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

    @PostMapping("/admin/orders/{id}/settle")
    public ApiResponse<Order> settle(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                     @RequestHeader("Idempotency-Key") UUID key) {
        return ApiResponse.ok(settlements.settle(actor, id, key));
    }
}
