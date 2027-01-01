package com.driveflow.modules.user.service;

import com.driveflow.common.PageResult;
import com.driveflow.modules.user.AccountData.AdminUserPatch;
import com.driveflow.modules.user.AccountData.Register;
import com.driveflow.modules.user.AccountData.Self;
import com.driveflow.modules.user.entity.Account;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.mapper.AccountMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/** F01 注册与本人资料，F02 管理员账号维护。服务层从已认证身份取操作者，不信任客户端角色。 */
@Service
public class AccountService {
    private final AccountMapper accounts;
    private final PasswordEncoder passwords;
    private final JdbcClient db;
    private final AdminAuditService audit;

    public AccountService(AccountMapper accounts, PasswordEncoder passwords, JdbcClient db, AdminAuditService audit) {
        this.accounts = accounts;
        this.passwords = passwords;
        this.db = db;
        this.audit = audit;
    }

    @Transactional
    public UserView register(Register input) {
        String username = input.username().strip();
        String nickname = input.nickname().strip();
        // 普通用户以手机号为登录账号：username 保存 11 位手机号，同时写入联系电话。
        if (!username.matches("1[3-9]\\d{9}")) throw invalid("INVALID_ACCOUNT_PHONE");
        if (nickname.isEmpty()) throw invalid("INVALID_NICKNAME");
        int passwordBytes = input.password().getBytes(StandardCharsets.UTF_8).length;
        if (passwordBytes == 0 || passwordBytes > 72) throw invalid("INVALID_PASSWORD");
        try {
            db.sql("""
                    INSERT INTO user_account(username, password_hash, nickname, phone, role, status)
                    VALUES (?,?,?,?,'USER','ACTIVE')
                    """)
                    .params(username, passwords.encode(input.password()), nickname, username).update();
        } catch (DuplicateKeyException ex) {
            // 两个请求同时注册同一手机号时由 username 唯一键兜底。
            throw new ResponseStatusException(CONFLICT, "USERNAME_TAKEN");
        }
        // 这里必须直接查询数据库，不能复用同一 MyBatis 会话插入前的空结果缓存。
        Account created = accounts.findByName(username);
        if (created == null) throw new IllegalStateException("注册后未找到账号");
        return created.view();
    }

    public UserView profile(long userId) {
        Account account = accounts.findById(userId);
        if (account == null) throw new ResponseStatusException(NOT_FOUND, "USER_NOT_FOUND");
        return account.view();
    }

    @Transactional
    public UserView updateSelf(long userId, Self input) {
        if (input.nickname() == null && input.phone() == null) throw invalid("EMPTY_PATCH");
        Account current = accounts.findByIdForUpdate(userId);
        if (current == null) throw new ResponseStatusException(NOT_FOUND, "USER_NOT_FOUND");
        String nickname = input.nickname() == null ? current.nickname() : nickname(input.nickname());
        String phone = input.phone() == null ? current.phone() : phone(input.phone());
        db.sql("UPDATE user_account SET nickname=?, phone=? WHERE id=?")
                .params(nickname, phone, userId).update();
        return accounts.findById(userId).view();
    }

    @Transactional
    public UserView updateAdmin(UserView actor, long id, AdminUserPatch input) {
        if (input.nickname() == null && input.phone() == null && input.status() == null) throw invalid("EMPTY_PATCH");
        Account current = accounts.findByIdForUpdate(id);
        if (current == null) throw new ResponseStatusException(NOT_FOUND, "USER_NOT_FOUND");
        String nickname = input.nickname() == null ? current.nickname() : nickname(input.nickname());
        String phone = input.phone() == null ? current.phone() : phone(input.phone());
        String status = input.status() == null ? current.status() : input.status().strip();
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) throw invalid("INVALID_STATUS");
        // 停用时递增会话版本，使旧令牌在重新启用后也不能继续使用。
        int bump = "DISABLED".equals(status) && !"DISABLED".equals(current.status()) ? 1 : 0;
        db.sql("UPDATE user_account SET nickname=?, phone=?, status=?, token_version=token_version+? WHERE id=?")
                .params(nickname, phone, status, bump, id).update();
        Account updated = accounts.findById(id);
        String action = "DISABLED".equals(status) && !"DISABLED".equals(current.status()) ? "USER_DISABLE"
                : "ACTIVE".equals(status) && !"ACTIVE".equals(current.status()) ? "USER_ENABLE" : "USER_UPDATE";
        Map<String, Object> before = snapshot(current);
        Map<String, Object> after = snapshot(updated);
        List<String> changed = new ArrayList<>();
        for (String key : before.keySet()) {
            if (!java.util.Objects.equals(before.get(key), after.get(key))) changed.add(key);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("username", updated.username());
        summary.put("changed", changed);
        summary.put("before", before);
        summary.put("after", after);
        audit.record(Long.parseLong(actor.id()), action, "USER", id, summary);
        return updated.view();
    }

    public PageResult<UserView> list(String username, String status, int page, int size) {
        String name = username == null ? null : username.strip();
        if (name != null && name.isEmpty()) name = null;
        String state = status == null ? null : status.strip();
        if (state != null && state.isEmpty()) state = null;
        if (state != null && !"ACTIVE".equals(state) && !"DISABLED".equals(state)) throw invalid("INVALID_STATUS");
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        Map<String, Object> params = new LinkedHashMap<>();
        if (name != null) {
            // LOCATE 把用户输入当普通文本匹配，无需拼接 LIKE 通配符。
            where.append(" AND LOCATE(:username, username) > 0");
            params.put("username", name);
        }
        if (state != null) {
            where.append(" AND status=:status");
            params.put("status", state);
        }
        long total = db.sql("SELECT COUNT(*) FROM user_account" + where).params(params).query(Long.class).single();
        Map<String, Object> pageParams = new LinkedHashMap<>(params);
        pageParams.put("size", size);
        pageParams.put("offset", (page - 1L) * size);
        List<UserView> items = db.sql("SELECT " + AccountMapper.COLUMNS + " FROM user_account" + where
                        + " ORDER BY created_at DESC, id DESC LIMIT :size OFFSET :offset")
                .params(pageParams).query(AccountService::mapAccount).list().stream().map(Account::view).toList();
        return new PageResult<>(items, page, size, total);
    }

    private static Account mapAccount(ResultSet rs, int row) throws SQLException {
        return new Account(rs.getLong("id"), rs.getString("username"), rs.getString("password_hash"),
                rs.getString("nickname"), rs.getString("phone"), rs.getString("role"), rs.getString("status"),
                rs.getInt("token_version"), rs.getObject("store_id", Long.class));
    }

    private static Map<String, Object> snapshot(Account account) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("nickname", account.nickname());
        value.put("phone", maskPhone(account.phone()));
        value.put("status", account.status());
        return value;
    }

    /** 审计只保留电话后四位。 */
    static String maskPhone(String phone) {
        if (phone == null) return null;
        if (phone.length() <= 4) return "****";
        return "*".repeat(phone.length() - 4) + phone.substring(phone.length() - 4);
    }

    private static String nickname(String value) {
        String text = value.strip();
        if (text.isEmpty() || text.length() > 40) throw invalid("INVALID_NICKNAME");
        return text;
    }

    private static String phone(String value) {
        String text = value.strip();
        if (text.length() > 24) throw invalid("INVALID_PHONE");
        return text.isEmpty() ? null : text;
    }

    private static ResponseStatusException invalid(String code) {
        return new ResponseStatusException(BAD_REQUEST, code);
    }
}
