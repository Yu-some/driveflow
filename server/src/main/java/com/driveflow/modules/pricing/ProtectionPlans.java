package com.driveflow.modules.pricing;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.user.entity.Account.UserView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;

import static org.springframework.http.HttpStatus.*;

/** 保障方案只追加版本。同一编码同时只有一个生效版本，停用后历史订单仍按成交版本读取。 */
@RestController
@RequestMapping("/api/v1/admin/protection-plans")
public class ProtectionPlans {
    public record Input(
            @NotNull @Pattern(regexp = "BASIC|PREMIUM") String code,
            @NotBlank @Size(max = 40) String name,
            @NotNull @DecimalMin("0.01") @Digits(integer = 8, fraction = 2) BigDecimal dailyFee,
            @NotNull @DecimalMin("0") @Digits(integer = 10, fraction = 2) BigDecimal deductible,
            @NotBlank @Size(max = 300) String terms) {}

    public record PlanRow(long id, String code, String name, int versionNo, String dailyFee, String deductible,
                          String terms, String status, String retiredAt) {}

    private final JdbcClient db;

    public ProtectionPlans(JdbcClient db) {
        this.db = db;
    }

    @GetMapping
    public ApiResponse<List<PlanRow>> list() {
        return ApiResponse.ok(db.sql("""
                SELECT id,code,name,version_no,daily_fee,deductible,terms,retired_at FROM protection_plan_version
                ORDER BY code,version_no DESC
                """).query(ProtectionPlans::map).list());
    }

    @PostMapping
    @ResponseStatus(CREATED)
    @Transactional
    public ApiResponse<PlanRow> publish(@AuthenticationPrincipal UserView actor, @Valid @RequestBody Input input) {
        var latest = db.sql("""
                SELECT version_no FROM protection_plan_version WHERE code=?
                ORDER BY version_no DESC LIMIT 1 FOR UPDATE
                """).param(input.code()).query(Integer.class).optional();
        int version = latest.orElse(0) + 1;
        db.sql("UPDATE protection_plan_version SET retired_at=NOW(3) WHERE code=? AND retired_at IS NULL")
                .param(input.code()).update();
        db.sql("""
                INSERT INTO protection_plan_version(code,name,version_no,daily_fee,deductible,terms,publisher_id)
                VALUES (?,?,?,?,?,?,?)
                """).params(input.code(), input.name().trim(), version, input.dailyFee(), input.deductible(),
                input.terms().trim(), Long.valueOf(actor.id())).update();
        return ApiResponse.ok(row(input.code(), version));
    }

    @PostMapping("/{versionId}/retire")
    @Transactional
    public ApiResponse<PlanRow> retire(@PathVariable long versionId) {
        var code = db.sql("SELECT code FROM protection_plan_version WHERE id=? AND retired_at IS NULL")
                .param(versionId).query(String.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "PLAN_NOT_ACTIVE"));
        db.sql("UPDATE protection_plan_version SET retired_at=NOW(3) WHERE id=?").param(versionId).update();
        return ApiResponse.ok(db.sql("""
                SELECT id,code,name,version_no,daily_fee,deductible,terms,retired_at FROM protection_plan_version
                WHERE id=?
                """).param(versionId).query(ProtectionPlans::map).single());
    }

    private PlanRow row(String code, int version) {
        return db.sql("""
                SELECT id,code,name,version_no,daily_fee,deductible,terms,retired_at FROM protection_plan_version
                WHERE code=? AND version_no=?
                """).params(code, version).query(ProtectionPlans::map).single();
    }

    private static PlanRow map(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        var retired = rs.getTimestamp("retired_at");
        return new PlanRow(rs.getLong("id"), rs.getString("code"), rs.getString("name"), rs.getInt("version_no"),
                rs.getString("daily_fee"), rs.getString("deductible"), rs.getString("terms"),
                retired == null ? "ACTIVE" : "RETIRED", retired == null ? null : retired.toInstant().toString());
    }
}
