package com.driveflow.modules.service;

import com.driveflow.common.ApiResponse;
import com.driveflow.common.PageResult;
import com.driveflow.modules.service.ServiceRequestService.DecisionInput;
import com.driveflow.modules.service.ServiceRequestService.RequestInput;
import com.driveflow.modules.service.ServiceRequestService.View;
import com.driveflow.modules.user.entity.Account.UserView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class ServiceRequestController {
    private final ServiceRequestService services;

    public ServiceRequestController(ServiceRequestService services) {
        this.services = services;
    }

    @GetMapping("/orders/{id}/service-requests")
    public ApiResponse<List<View>> mine(@AuthenticationPrincipal UserView actor, @PathVariable long id) {
        return ApiResponse.ok(services.forOrder(actor, id));
    }

    @PostMapping("/orders/{id}/service-requests")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<View> submit(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                    @RequestHeader("Idempotency-Key") UUID key,
                                    @Valid @RequestBody RequestInput input) {
        return ApiResponse.ok(services.submit(actor, id, key, input));
    }

    @GetMapping("/admin/service-requests")
    public ApiResponse<PageResult<View>> list(@AuthenticationPrincipal UserView actor,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ApiResponse.ok(services.list(actor, status, page, size));
    }

    @PostMapping("/admin/service-requests/{id}/decision")
    public ApiResponse<View> decide(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                    @RequestHeader("Idempotency-Key") UUID key,
                                    @Valid @RequestBody DecisionInput input) {
        return ApiResponse.ok(services.decide(actor, id, key, input));
    }
}
