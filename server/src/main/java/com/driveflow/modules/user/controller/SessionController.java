package com.driveflow.modules.user.controller;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.service.SessionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class SessionController {
    private final SessionService sessions;

    public SessionController(SessionService sessions) {
        this.sessions = sessions;
    }

    public record Login(@NotBlank @Size(max = 40) String username, @NotBlank @Size(max = 72) String password) {}

    @PostMapping("/auth/login")
    public ApiResponse<SessionService.Session> login(@Valid @RequestBody Login input) {
        return ApiResponse.ok(sessions.login(input.username(), input.password()));
    }

    @GetMapping("/me")
    public ApiResponse<UserView> me(@AuthenticationPrincipal UserView user) {
        return ApiResponse.ok(user);
    }

    @PostMapping("/auth/logout")
    public ApiResponse<?> logout(@AuthenticationPrincipal UserView user) {
        sessions.logout(user.id());
        return ApiResponse.ok(Map.of("id", user.id()));
    }
}
