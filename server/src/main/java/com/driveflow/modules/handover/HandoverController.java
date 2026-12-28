package com.driveflow.modules.handover;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.handover.HandoverService;
import com.driveflow.modules.order.OrderData.Order;
import com.driveflow.modules.user.entity.Account.UserView;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class HandoverController {
    private final HandoverService handovers;

    public HandoverController(HandoverService handovers) {
        this.handovers = handovers;
    }

    @PostMapping("/admin/orders/{id}/checkout")
    public ApiResponse<Order> checkout(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                        @RequestHeader("Idempotency-Key") UUID key,
                                        @Valid @RequestBody HandoverInput input) {
        return ApiResponse.ok(handovers.checkout(actor, id, key, input));
    }

    @PostMapping("/admin/orders/{id}/return")
    public ApiResponse<Order> returnCar(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                        @RequestHeader("Idempotency-Key") UUID key,
                                        @Valid @RequestBody HandoverInput input) {
        return ApiResponse.ok(handovers.returnCar(actor, id, key, input));
    }
}
