package com.driveflow.modules.user.license;

import com.driveflow.common.PageResult;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileStorageService;
import com.driveflow.modules.user.license.DriverLicenseData.*;
import com.driveflow.modules.user.service.AdminAuditService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;

/**
 * C1/C2 模拟驾驶资格：用户上传虚构证件、总部人工审核，资格有效期与准驾车型由服务端判定。
 * 不接交管或 OCR；A 在提交/交车前调用 eligibility/requireEligible，D 可读取模拟免押资格。
 */
@Service
public class DriverLicenseService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Set<String> CLASSES = Set.of("C1", "C2");
    private static final Set<String> STATUSES = Set.of("PENDING_REVIEW", "APPROVED", "REJECTED", "SUPERSEDED");
    private final JdbcClient db;
    private final Clock clock;
    private final AdminAuditService audit;
    private final FileStorageService files;
    private final byte[] hmacKey;

    public DriverLicenseService(JdbcClient db, Clock clock, AdminAuditService audit, FileStorageService files,
                                @Value("${driveflow.license-hmac-secret:${driveflow.jwt-secret}}") String secret) {
        this.db = db;
        this.clock = clock;
        this.audit = audit;
        this.files = files;
        this.hmacKey = ("driveflow-license:" + secret).getBytes(StandardCharsets.UTF_8);
    }

    private record SubmissionRow(long id, long userId, String verifiedName, String idNumberHmac,
                                 String idNumberMasked, String licenseNoHmac, String licenseNoMasked,
                                 String licenseClass, LocalDate validFrom, LocalDate validUntil,
                                 long frontFileId, long backFileId, String status, String rejectReason,
                                 Long reviewedBy, Instant reviewedAt, Instant createdAt) {}

    private LocalDate today() {
        return LocalDate.now(clock.withZone(ZONE));
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    }

    private String hmac(String normalized) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("无法计算证件摘要", ex);
        }
    }

    private static String mask(String value) {
        int n = value.length();
        if (n <= 4) return "*".repeat(n);
        int keep = n <= 8 ? 2 : 3;
        return value.substring(0, keep) + "*".repeat(n - keep - 4) + value.substring(n - 4);
    }

    private SubmissionView view(SubmissionRow row) {
        return new SubmissionView(row.id(), row.status(), row.verifiedName(), row.idNumberMasked(),
                row.licenseNoMasked(), row.licenseClass(), row.validFrom(), row.validUntil(),
                row.frontFileId(), row.backFileId(), row.rejectReason(), row.reviewedBy(), row.reviewedAt(),
                row.createdAt());
    }

    private SubmissionRow find(long id, boolean lock) {
        return db.sql("""
                SELECT id,user_id,verified_name,id_number_hmac,id_number_masked,license_no_hmac,license_no_masked,
                       license_class,valid_from,valid_until,front_file_id,back_file_id,status,reject_reason,
                       reviewed_by,reviewed_at,created_at
                  FROM driver_license_submission WHERE id=?""" + (lock ? " FOR UPDATE" : ""))
                .param(id).query((rs, n) -> new SubmissionRow(rs.getLong("id"), rs.getLong("user_id"),
                        rs.getString("verified_name"), rs.getString("id_number_hmac"), rs.getString("id_number_masked"),
                        rs.getString("license_no_hmac"), rs.getString("license_no_masked"), rs.getString("license_class"),
                        rs.getObject("valid_from", LocalDate.class), rs.getObject("valid_until", LocalDate.class),
                        rs.getLong("front_file_id"), rs.getLong("back_file_id"), rs.getString("status"),
                        rs.getString("reject_reason"), rs.getObject("reviewed_by", Long.class),
                        rs.getTimestamp("reviewed_at") == null ? null : rs.getTimestamp("reviewed_at").toInstant(),
                        rs.getTimestamp("created_at").toInstant())).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "LICENSE_SUBMISSION_NOT_FOUND"));
    }

    @Transactional
    public SubmissionView submit(UserView actor, Submit input) {
        if (actor == null || !"USER".equals(actor.role())) {
            throw new ResponseStatusException(FORBIDDEN, "LICENSE_USER_ONLY");
        }
        long userId = Long.parseLong(actor.id());
        String name = input.verifiedName().strip();
        if (name.isEmpty() || name.length() > 40) throw invalid("INVALID_LICENSE_NAME");
        String idNumber = normalize(input.idNumber());
        String licenseNo = normalize(input.licenseNo());
        if (!idNumber.matches("[A-Z0-9-]{6,32}") || !licenseNo.matches("[A-Z0-9-]{6,32}")) {
            throw invalid("INVALID_LICENSE_NUMBER");
        }
        String licenseClass = normalize(input.licenseClass());
        if (!CLASSES.contains(licenseClass)) throw invalid("INVALID_LICENSE_CLASS");
        if (input.validFrom().isAfter(input.validUntil())) throw invalid("INVALID_LICENSE_PERIOD");
        if (input.validUntil().isBefore(today())) throw new ResponseStatusException(BAD_REQUEST, "LICENSE_EXPIRED");
        long front = files.requireOwnLicenseDocument(actor, input.frontFileId());
        long back = files.requireOwnLicenseDocument(actor, input.backFileId());
        if (front == back) throw invalid("INVALID_LICENSE_FILE");
        String idHmac = hmac(idNumber), licenseHmac = hmac(licenseNo);

        // 串行化同一账号和同一证件的提交，避免并发重复占用已认证资格。
        db.sql("SELECT id FROM user_account WHERE id=? FOR UPDATE").param(userId).query(Long.class).single();
        int bound = db.sql("""
                SELECT COUNT(*) FROM driver_license
                 WHERE user_id<>? AND (license_no_hmac=? OR id_number_hmac=?)
                """).params(userId, licenseHmac, idHmac).query(Integer.class).single();
        int pending = db.sql("""
                SELECT COUNT(*) FROM driver_license_submission
                 WHERE user_id<>? AND status IN ('PENDING_REVIEW','APPROVED')
                   AND (license_no_hmac=? OR id_number_hmac=?)
                """).params(userId, licenseHmac, idHmac).query(Integer.class).single();
        if (bound > 0 || pending > 0) throw new ResponseStatusException(CONFLICT, "LICENSE_ALREADY_BOUND");

        db.sql("""
                UPDATE driver_license_submission SET status='SUPERSEDED', reject_reason='已提交新资料'
                 WHERE user_id=? AND status='PENDING_REVIEW'
                """).param(userId).update();
        db.sql("""
                INSERT INTO driver_license_submission(user_id,verified_name,id_number_hmac,id_number_masked,
                    license_no_hmac,license_no_masked,license_class,valid_from,valid_until,front_file_id,back_file_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """).params(userId, name, idHmac, mask(idNumber), licenseHmac, mask(licenseNo), licenseClass,
                input.validFrom(), input.validUntil(), front, back).update();
        long id = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        return view(find(id, false));
    }

    public Status status(UserView actor) {
        long userId = Long.parseLong(actor.id());
        SubmissionView latest = db.sql("SELECT id FROM driver_license_submission WHERE user_id=? ORDER BY id DESC LIMIT 1")
                .param(userId).query(Long.class).optional().map(id -> view(find(id, false))).orElse(null);
        LicenseView current = current(userId);
        boolean valid = current != null && !current.validUntil().isBefore(today());
        boolean effective = valid && !current.validFrom().isAfter(today());
        String status = valid ? "VERIFIED" : current != null ? "EXPIRED"
                : latest == null ? "MISSING" : latest.status();
        boolean eligible = effective && CLASSES.contains(current.licenseClass());
        return new Status(status, eligible, eligible && current.depositFreeEligible(), current, latest);
    }

    private LicenseView current(long userId) {
        return db.sql("""
                SELECT verified_name,id_number_masked,license_no_masked,license_class,valid_from,valid_until,
                       deposit_free_eligible,submission_id,verified_at
                  FROM driver_license WHERE user_id=?
                """).param(userId).query((rs, n) -> new LicenseView(rs.getString("verified_name"),
                rs.getString("id_number_masked"), rs.getString("license_no_masked"), rs.getString("license_class"),
                rs.getObject("valid_from", LocalDate.class), rs.getObject("valid_until", LocalDate.class),
                rs.getBoolean("deposit_free_eligible"), rs.getLong("submission_id"),
                rs.getTimestamp("verified_at").toInstant())).optional().orElse(null);
    }

    /** 兼容旧调用：从当天起算到租期结束日，要求驾驶资格在租期内持续有效。 */
    public Eligibility eligibility(long userId, LocalDate throughDate, String requiredClass) {
        return eligibility(userId, null, throughDate, requiredClass);
    }

    /**
     * 向 A/B/D 提供：从租期开始日到结束日（含首尾）都必须落在驾驶证有效期内，
     * 且准驾车型相符；C2 可租自动挡小型车，C1 范围更大。
     */
    public Eligibility eligibility(long userId, LocalDate fromDate, LocalDate throughDate, String requiredClass) {
        LicenseView current = current(userId);
        if (current == null) return new Eligibility("LICENSE_REQUIRED", false, false, null, null);
        LocalDate from = fromDate == null ? today() : fromDate;
        LocalDate through = throughDate == null ? today() : throughDate;
        if (current.validUntil().isBefore(today()) || current.validUntil().isBefore(through)) {
            return new Eligibility("LICENSE_EXPIRED", false, false, current.licenseClass(), current.validUntil());
        }
        if (current.validFrom().isAfter(from)) {
            return new Eligibility("LICENSE_NOT_YET_VALID", false, false, current.licenseClass(), current.validUntil());
        }
        String needed = normalize(requiredClass);
        boolean covers = needed.isBlank() || "C2".equals(needed) || "AUTO".equals(needed)
                ? CLASSES.contains(current.licenseClass())
                : "C1".equals(needed) && "C1".equals(current.licenseClass());
        if (!covers) return new Eligibility("LICENSE_CLASS_MISMATCH", false, false,
                current.licenseClass(), current.validUntil());
        return new Eligibility("ELIGIBLE", true, current.depositFreeEligible(), current.licenseClass(), current.validUntil());
    }

    /** 自动挡小型车 C1/C2 均可驾驶，手动挡只允许 C1。未知挡位按车辆默认自动挡处理。 */
    public static String requiredClass(String gearbox) {
        return "MANUAL".equalsIgnoreCase(gearbox) ? "C1" : "C2";
    }

    public Eligibility requireEligible(long userId, LocalDate throughDate, String requiredClass) {
        return requireEligible(userId, null, throughDate, requiredClass);
    }

    public Eligibility requireEligible(long userId, LocalDate fromDate, LocalDate throughDate, String requiredClass) {
        Eligibility value = eligibility(userId, fromDate, throughDate, requiredClass);
        if (!value.eligible()) throw new ResponseStatusException(CONFLICT, value.status());
        return value;
    }

    public PageResult<SubmissionView> list(String status, int page, int size) {
        String filter = status == null || status.isBlank() ? null : status.strip().toUpperCase(Locale.ROOT);
        if (filter != null && !STATUSES.contains(filter)) throw invalid("INVALID_STATUS");
        long total = db.sql("SELECT COUNT(*) FROM driver_license_submission WHERE (:status IS NULL OR status=:status)")
                .param("status", filter).query(Long.class).single();
        List<SubmissionView> items = db.sql("""
                SELECT id FROM driver_license_submission WHERE (:status IS NULL OR status=:status)
                 ORDER BY id DESC LIMIT :size OFFSET :offset
                """).param("status", filter).param("size", size).param("offset", (page - 1L) * size)
                .query(Long.class).list().stream()
                .map(id -> view(find(id, false))).toList();
        return new PageResult<>(items, page, size, total);
    }

    public SubmissionView detail(long id) {
        return view(find(id, false));
    }

    @Transactional
    public SubmissionView review(UserView actor, long id, Review input) {
        if (actor == null || !"ADMIN".equals(actor.role()) || actor.storeId() != null) {
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        }
        SubmissionRow row = find(id, true);
        if (!"PENDING_REVIEW".equals(row.status())) throw new ResponseStatusException(CONFLICT, "INVALID_STATE");
        long actorId = Long.parseLong(actor.id());
        Instant now = clock.instant();
        if (input.approve()) {
            int conflict = db.sql("""
                    SELECT COUNT(*) FROM driver_license WHERE user_id<>? AND (license_no_hmac=? OR id_number_hmac=?)
                    """).params(row.userId(), row.licenseNoHmac(), row.idNumberHmac()).query(Integer.class).single();
            if (conflict > 0) throw new ResponseStatusException(CONFLICT, "LICENSE_ALREADY_BOUND");
            boolean depositFree = Boolean.TRUE.equals(input.depositFreeEligible());
            try {
                db.sql("""
                        INSERT INTO driver_license(user_id,submission_id,verified_name,id_number_masked,id_number_hmac,
                            license_no_masked,license_no_hmac,license_class,valid_from,valid_until,
                            deposit_free_eligible,verified_by,verified_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                        ON DUPLICATE KEY UPDATE submission_id=VALUES(submission_id), verified_name=VALUES(verified_name),
                            id_number_masked=VALUES(id_number_masked), id_number_hmac=VALUES(id_number_hmac),
                            license_no_masked=VALUES(license_no_masked), license_no_hmac=VALUES(license_no_hmac),
                            license_class=VALUES(license_class), valid_from=VALUES(valid_from),
                            valid_until=VALUES(valid_until), deposit_free_eligible=VALUES(deposit_free_eligible),
                            verified_by=VALUES(verified_by), verified_at=VALUES(verified_at)
                        """).params(row.userId(), row.id(), row.verifiedName(), row.idNumberMasked(), row.idNumberHmac(),
                        row.licenseNoMasked(), row.licenseNoHmac(), row.licenseClass(), row.validFrom(), row.validUntil(),
                        depositFree, actorId, Timestamp.from(now)).update();
            } catch (DuplicateKeyException ex) {
                throw new ResponseStatusException(CONFLICT, "LICENSE_ALREADY_BOUND");
            }
            db.sql("""
                    UPDATE driver_license_submission SET status='APPROVED',reject_reason=NULL,
                        reviewed_by=?,reviewed_at=? WHERE id=?
                    """).params(actorId, Timestamp.from(now), id).update();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("submissionId", id);
            summary.put("userId", row.userId());
            summary.put("licenseClass", row.licenseClass());
            summary.put("licenseNoMasked", row.licenseNoMasked());
            summary.put("depositFreeEligible", depositFree);
            audit.record(actorId, "DRIVER_LICENSE_APPROVED", "USER", row.userId(), summary);
        } else {
            String reason = input.reason() == null ? "" : input.reason().strip();
            if (reason.isEmpty() || reason.length() > 300) throw invalid("INVALID_REASON");
            db.sql("""
                    UPDATE driver_license_submission SET status='REJECTED',reject_reason=?,
                        reviewed_by=?,reviewed_at=? WHERE id=?
                    """).params(reason, actorId, Timestamp.from(now), id).update();
            audit.record(actorId, "DRIVER_LICENSE_REJECTED", "USER", row.userId(),
                    Map.of("submissionId", id, "reason", reason));
        }
        return view(find(id, false));
    }

    /** 总部账号列表按 userId 批量读取资格状态；只返回展示摘要，不返回证件号或文件。 */
    public List<UserLicenseBrief> statuses(List<Long> userIds) {
        return userIds.stream().distinct().map(userId -> {
            SubmissionView latest = db.sql("SELECT id FROM driver_license_submission WHERE user_id=? ORDER BY id DESC LIMIT 1")
                    .param(userId).query(Long.class).optional().map(id -> view(find(id, false))).orElse(null);
            LicenseView current = current(userId);
            boolean valid = current != null && !current.validUntil().isBefore(today());
            boolean effective = valid && !current.validFrom().isAfter(today());
            String status = valid ? "VERIFIED" : current != null ? "EXPIRED"
                    : latest == null ? "MISSING" : latest.status();
            boolean eligible = effective && CLASSES.contains(current.licenseClass());
            LocalDate until = current != null ? current.validUntil() : latest == null ? null : latest.validUntil();
            return new UserLicenseBrief(userId, status, eligible, eligible && current.depositFreeEligible(), until);
        }).toList();
    }

    private static ResponseStatusException invalid(String code) {
        return new ResponseStatusException(BAD_REQUEST, code);
    }
}
