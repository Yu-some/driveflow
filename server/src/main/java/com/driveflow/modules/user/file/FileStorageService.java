package com.driveflow.modules.user.file;

import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileData.Download;
import com.driveflow.modules.user.file.FileData.Scope;
import com.driveflow.modules.user.file.FileData.Stored;
import com.driveflow.modules.user.file.FileData.Uploaded;
import com.driveflow.modules.user.service.AdminAuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * M01 文件服务：上传仅限管理员，按文件头识别真实类型，文件随机命名并放在受控目录。
 * 公开车图匿名可读；交接凭证由 handover_photo → handover → rental_order.user_id 反查归属。
 */
@Service
public class FileStorageService {
    private static final Logger LOG = LoggerFactory.getLogger(FileStorageService.class);
    public static final long MAX_BYTES = 5L * 1024 * 1024;

    private final JdbcClient db;
    private final AdminAuditService audit;
    private final Path root;

    public FileStorageService(JdbcClient db, AdminAuditService audit,
                              @Value("${driveflow.file-storage-dir:./data/files}") String directory) {
        this.db = db;
        this.audit = audit;
        this.root = Paths.get(directory).toAbsolutePath().normalize();
    }

    @Transactional
    public Uploaded upload(UserView actor, String scopeValue, MultipartFile file) {
        requireAdmin(actor);
        Scope scope = parseScope(scopeValue);
        if (scope == Scope.LICENSE) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE");
        return persist(actor, scope, file);
    }

    /** 普通用户只能上传自己的自助交接凭证或服务工单照片；文件私有，按订单授权读取。 */
    @Transactional
    public Uploaded uploadUserPhoto(UserView actor, String scopeValue, MultipartFile file) {
        if (actor == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        Scope scope = parseScope(scopeValue);
        if (scope != Scope.HANDOVER && scope != Scope.SERVICE_REQUEST)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE");
        return persist(actor, scope, file);
    }

    /** 普通用户只能上传自己的驾驶资格附件；LICENSE 文件私有，仅本人、总部可读。 */
    @Transactional
    public Uploaded uploadLicenseDocument(UserView actor, MultipartFile file) {
        if (actor == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        if (!"USER".equals(actor.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "LICENSE_USER_ONLY");
        }
        return persist(actor, Scope.LICENSE, file);
    }

    private Uploaded persist(UserView actor, Scope scope, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "EMPTY_FILE");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取上传文件", ex);
        }
        if (bytes.length == 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "EMPTY_FILE");
        if (bytes.length > MAX_BYTES) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE");
        String mimeType = detectMime(bytes);
        if (mimeType == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_FILE_TYPE");

        String extension = "image/png".equals(mimeType) ? ".png" : ".jpg";
        String storageKey = UUID.randomUUID().toString().replace("-", "") + extension;
        Path target = root.resolve(storageKey).normalize();
        if (!target.startsWith(root)) throw new IllegalStateException("非法的文件存储路径");

        boolean written = false;
        try {
            Files.createDirectories(root);
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            written = true;
            db.sql("""
                    INSERT INTO file_asset(uploader_id, storage_key, mime_type, byte_size, scope)
                    VALUES (?,?,?,?,?)
                    """)
                    .params(Long.parseLong(actor.id()), storageKey, mimeType, bytes.length, scope.name()).update();
            long id = db.sql("SELECT id FROM file_asset WHERE storage_key = ?").param(storageKey)
                    .query(Long.class).single();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("scope", scope.name());
            summary.put("mimeType", mimeType);
            summary.put("byteSize", bytes.length);
            summary.put("originalName", safeName(file.getOriginalFilename()));
            audit.record(Long.parseLong(actor.id()), scope == Scope.LICENSE ? "LICENSE_FILE_UPLOAD" : "FILE_UPLOAD",
                    "FILE", id, summary);
            // 事务在提交前失败或回滚时，清理已经落盘的随机文件，避免孤立文件被当作有效凭证。
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) deleteQuietly(target);
                    }
                });
            }
            return new Uploaded(id, scope, mimeType, bytes.length);
        } catch (IOException ex) {
            deleteQuietly(target);
            throw new IllegalStateException("无法保存上传文件", ex);
        } catch (RuntimeException ex) {
            if (written) deleteQuietly(target);
            throw ex;
        }
    }

    /**
     * 供交接模块在写入 handover_photo 前调用：C 统一判定凭证编号合法、范围 HANDOVER 且文件确实存在。
     * 不限定上传者，同一门店的其他管理员也可把已上传的交接照片关联到由其办理的交接单。
     * 只校验并返回规范化主键，不写其他模块的关联表；失败统一为业务码 INVALID_PHOTO（400）。
     */
    public long requireHandoverPhoto(String rawId) {
        if (rawId == null || rawId.isBlank()) throw invalidPhoto();
        long id;
        try {
            id = Long.parseLong(rawId.strip());
        } catch (NumberFormatException ex) {
            throw invalidPhoto();
        }
        Stored stored = findStored(id);
        if (stored == null) throw invalidPhoto();
        if (!"HANDOVER".equals(stored.scope())) throw invalidPhoto();
        Path target = root.resolve(stored.storageKey()).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) {
            LOG.warn("交接凭证记录存在但存储内容缺失 fileId={}", id);
            throw invalidPhoto();
        }
        return stored.id();
    }

    public long requireOwnHandoverPhoto(String rawId, long uploaderId) {
        long id = requireHandoverPhoto(rawId);
        if (findStored(id).uploaderId() != uploaderId) throw invalidPhoto();
        return id;
    }

    /** 工单照片必须由提交人上传、用途为 SERVICE_REQUEST、文件真实存在。 */
    public long requireServiceRequestPhoto(String rawId, long uploaderId) {
        if (rawId == null || rawId.isBlank()) throw invalidPhoto();
        long id;
        try {
            id = Long.parseLong(rawId.strip());
        } catch (NumberFormatException ex) {
            throw invalidPhoto();
        }
        Stored stored = findStored(id);
        if (stored == null || !"SERVICE_REQUEST".equals(stored.scope()) || stored.uploaderId() != uploaderId)
            throw invalidPhoto();
        Path target = root.resolve(stored.storageKey()).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) {
            LOG.warn("工单照片记录存在但存储内容缺失 fileId={}", id);
            throw invalidPhoto();
        }
        return stored.id();
    }

    /** 驾驶资格提交只能引用本人刚上传的 LICENSE 私有文件，文件必须真实存在。 */
    public long requireOwnLicenseDocument(UserView actor, String rawId) {
        long id;
        try {
            id = Long.parseLong(rawId == null ? "" : rawId.strip());
        } catch (NumberFormatException ex) {
            throw invalidLicenseFile();
        }
        Stored stored = findStored(id);
        if (actor == null || stored == null || !"LICENSE".equals(stored.scope())
                || stored.uploaderId() != Long.parseLong(actor.id())) throw invalidLicenseFile();
        Path target = root.resolve(stored.storageKey()).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) throw invalidLicenseFile();
        return id;
    }

    private static ResponseStatusException invalidLicenseFile() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_LICENSE_FILE");
    }

    private Stored findStored(long id) {
        return db.sql("""
                        SELECT id, uploader_id, storage_key, mime_type, byte_size, scope
                        FROM file_asset WHERE id = ?
                        """).param(id)
                .query((rs, n) -> new Stored(rs.getLong("id"), rs.getLong("uploader_id"),
                        rs.getString("storage_key"), rs.getString("mime_type"), rs.getInt("byte_size"),
                        rs.getString("scope")))
                .optional().orElse(null);
    }

    private static ResponseStatusException invalidPhoto() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_PHOTO");
    }

    public Download download(UserView actor, long id) {
        Stored stored = findStored(id);
        if (stored == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND");
        if (!"VEHICLE".equals(stored.scope())) {
            if (actor == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
            boolean headquarters = "ADMIN".equals(actor.role()) && actor.storeId() == null;
            boolean ownLicense = "LICENSE".equals(stored.scope()) && stored.uploaderId() == Long.parseLong(actor.id());
            boolean ownUserUpload = "USER".equals(actor.role()) && stored.uploaderId() == Long.parseLong(actor.id())
                    && ("HANDOVER".equals(stored.scope()) || "SERVICE_REQUEST".equals(stored.scope()));
            if (!headquarters && !ownLicense && !ownUserUpload) {
                long owned = db.sql("""
                                SELECT COUNT(*) FROM handover_photo hp
                                JOIN handover h ON h.id = hp.handover_id
                                JOIN rental_order o ON o.id = h.order_id
                                WHERE hp.file_id = ? AND (o.user_id = ? OR ? IN (o.pickup_store_id,o.return_store_id))
                                """)
                        .params(id, Long.parseLong(actor.id()), actor.storeId()).query(Long.class).single();
                if (owned == 0 && "SERVICE_REQUEST".equals(stored.scope())) {
                    owned = db.sql("""
                            SELECT COUNT(*) FROM service_request_photo sp
                            JOIN service_request sr ON sr.id=sp.request_id
                            JOIN rental_order o ON o.id=sr.order_id
                            WHERE sp.file_id=? AND (o.user_id=? OR ? IN (o.pickup_store_id,o.return_store_id)
                                  OR sr.store_id=?)
                            """).params(id, Long.parseLong(actor.id()), actor.storeId(), actor.storeId())
                            .query(Long.class).single();
                }
                if (owned == 0 && "HANDOVER".equals(stored.scope()) && actor.storeId() != null) {
                    // 自助还车待复核时照片尚未写入 handover_photo，只挂在 self_handover.photo_ids；
                    // 约定还车店需要据此核对里程、车位和前后车况照片。
                    owned = db.sql("""
                            SELECT COUNT(*) FROM self_handover s
                             WHERE s.store_id=? AND s.kind='RETURN'
                               AND JSON_CONTAINS(s.photo_ids, CAST(? AS JSON))
                            """).params(actor.storeId(), String.valueOf(id)).query(Long.class).single();
                }
                boolean linkedSwap = false;
                if (owned == 0 && "HANDOVER".equals(stored.scope())) {
                    var swapOwners = db.sql("""
                            SELECT o.user_id,o.pickup_store_id,o.return_store_id
                              FROM order_change c JOIN rental_order o ON o.id=c.order_id
                             WHERE c.kind='SWAP' AND (JSON_CONTAINS(c.swap_evidence, :photo, '$.original.photoIds')
                                OR JSON_CONTAINS(c.swap_evidence, :photo, '$.replacement.photoIds'))
                            """).param("photo", "\"" + id + "\"")
                            .query((rs, n) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}).list();
                    linkedSwap = !swapOwners.isEmpty();
                    long actorId = Long.parseLong(actor.id());
                    owned = swapOwners.stream().filter(order -> order[0] == actorId || actor.storeId() != null
                            && (order[1] == actor.storeId() || order[2] == actor.storeId())).count();
                }
                // 门店上传者可在凭证尚未关联订单时预览自己的文件；一旦关联到其他门店订单，
                // 只能按订单的取车店/约定还车店规则读取，不能再凭上传者身份跨店查看。
                boolean ownUnlinked = !linkedSwap && actor.storeId() != null && stored.uploaderId() == Long.parseLong(actor.id())
                        && db.sql("SELECT COUNT(*) FROM handover_photo WHERE file_id=?").param(id)
                        .query(Long.class).single() == 0;
                if (owned == 0 && !ownUnlinked) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND");
                }
            }
        }
        Path target = root.resolve(stored.storageKey()).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) {
            LOG.warn("文件记录存在但存储内容缺失 fileId={}", id);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND");
        }
        try {
            byte[] bytes = Files.readAllBytes(target);
            String extension = "image/png".equals(stored.mimeType()) ? ".png" : ".jpg";
            return new Download(bytes, stored.mimeType(), "file-" + id + extension, "VEHICLE".equals(stored.scope()));
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取文件内容", ex);
        }
    }

    public static String detectMime(byte[] bytes) {
        if (bytes != null && bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A) {
            return "image/png";
        }
        if (bytes != null && bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        return null;
    }

    private static Scope parseScope(String value) {
        if (value == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE");
        try {
            return Scope.valueOf(value.strip());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE");
        }
    }

    private static void requireAdmin(UserView actor) {
        if (actor == null || !"ADMIN".equals(actor.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
    }

    private static String safeName(String name) {
        if (name == null) return null;
        String clean = name.replace('\\', '/');
        int slash = clean.lastIndexOf('/');
        if (slash >= 0) clean = clean.substring(slash + 1);
        // 仅保留展示用途，限制长度并去掉控制字符；存储和访问始终使用随机名。
        clean = clean.replaceAll("[\\p{Cntrl}]", "");
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            LOG.warn("清理未提交文件失败 {}", path.getFileName(), ex);
        }
    }
}
