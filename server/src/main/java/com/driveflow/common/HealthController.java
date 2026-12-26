package com.driveflow.common;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class HealthController {
    private final JdbcTemplate db;

    public HealthController(JdbcTemplate db) {
        this.db = db;
    }

    @GetMapping("/api/v1/health")
    public ApiResponse<?> check() {
        db.queryForObject("SELECT 1", Integer.class);
        return ApiResponse.ok(Map.of("status", "UP"));
    }

    @GetMapping("/api/v1/admin/health")
    public ApiResponse<?> checkAdmin() {
        return check();
    }
}
