package com.driveflow.modules.handover;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.user.entity.Account.UserView;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** T21 自助取还入口：本人提交与查看、门店复核、门店自助能力配置。 */
@RestController
@RequestMapping("/api/v1")
public class SelfHandoverController {
    private final SelfHandoverService self;

    public SelfHandoverController(SelfHandoverService self) {
        this.self = self;
    }

    @PostMapping("/orders/{id}/self-checkout")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<SelfHandoverService.View> checkout(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                          @RequestHeader("Idempotency-Key") UUID key,
                                                          @RequestBody SelfHandoverService.Input input) {
        return ApiResponse.ok(self.selfCheckout(actor, id, key, input));
    }

    @PostMapping("/orders/{id}/self-return")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<SelfHandoverService.View> selfReturn(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                             @RequestHeader("Idempotency-Key") UUID key,
                                                             @RequestBody SelfHandoverService.Input input) {
        return ApiResponse.ok(self.selfReturn(actor, id, key, input));
    }

    @GetMapping("/orders/{id}/self-handovers")
    public ApiResponse<List<SelfHandoverService.View>> list(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        return ApiResponse.ok(self.list(actor, id));
    }

    @GetMapping("/admin/self-returns")
    public ApiResponse<List<SelfHandoverService.View>> pending(@AuthenticationPrincipal UserView actor,
                                                               @RequestParam(required = false) String status) {
        return ApiResponse.ok(self.pendingReturns(actor, status));
    }

    @PostMapping("/admin/orders/{id}/self-returns/{submissionId}/decision")
    public ApiResponse<SelfHandoverService.View> decide(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                         @PathVariable long submissionId,
                                                         @RequestHeader("Idempotency-Key") UUID key,
                                                         @RequestBody SelfHandoverService.Review input) {
        return ApiResponse.ok(self.decide(actor, id, submissionId, key, input));
    }

    @GetMapping("/stores/{id}/self-service")
    public ApiResponse<Map<String, Object>> capability(@PathVariable long id) {
        return ApiResponse.ok(self.capability(id));
    }

    @PatchMapping("/admin/stores/{id}/self-service")
    public ApiResponse<Map<String, Object>> configure(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                                       @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(self.configure(actor, id, body));
    }
}
