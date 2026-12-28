package com.driveflow.modules.user.controller;

import com.driveflow.common.ApiResponse;
import com.driveflow.common.PageResult;
import com.driveflow.modules.user.AccountData.AdminUserPatch;
import com.driveflow.modules.user.AccountData.Register;
import com.driveflow.modules.user.AccountData.Self;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.service.AccountService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v1")
public class AccountController {
    private final AccountService accounts;

    public AccountController(AccountService accounts) {
        this.accounts = accounts;
    }

    @PostMapping("/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<UserView> register(@Valid @RequestBody Register input) {
        return ApiResponse.ok(accounts.register(input));
    }

    @PatchMapping("/me")
    public ApiResponse<UserView> updateSelf(@AuthenticationPrincipal UserView actor, @Valid @RequestBody Self input) {
        return ApiResponse.ok(accounts.updateSelf(Long.parseLong(actor.id()), input));
    }

    @GetMapping("/admin/users")
    public ApiResponse<PageResult<UserView>> list(@RequestParam Map<String, String> params,
            @RequestParam(required = false) String username, @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        if (!Set.of("username", "status", "page", "size").containsAll(params.keySet())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_FILTER");
        }
        return ApiResponse.ok(accounts.list(username, status, page, size));
    }

    @PatchMapping("/admin/users/{id}")
    public ApiResponse<UserView> updateAdmin(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                             @Valid @RequestBody AdminUserPatch input) {
        return ApiResponse.ok(accounts.updateAdmin(actor, id, input));
    }
}
