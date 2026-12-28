package com.driveflow.modules.news;

import com.driveflow.common.PageResult;
import com.driveflow.modules.news.NewsData.Article;
import com.driveflow.modules.news.NewsData.Create;
import com.driveflow.modules.news.NewsData.Patch;
import com.driveflow.modules.news.NewsData.Row;
import com.driveflow.modules.news.NewsData.Status;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.service.AdminAuditService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * M02 资讯与活动。公开列表与详情共用同一个生效窗口：已发布且 publish_at <= now < expire_at（到期为空表示不限）。
 * 发布状态保持 PUBLISHED，定时通过未来 publish_at 表达，过期通过 expire_at 过滤，无需定时任务改写状态。
 */
@Service
public class NewsService {
    private static final String COLUMNS = "id, title, body, category, status, publish_at, expire_at, author_id";
    private static final String ACTIVE = "status = 'PUBLISHED' AND publish_at <= ? AND (expire_at IS NULL OR expire_at > ?)";

    private final JdbcClient db;
    private final Clock clock;
    private final AdminAuditService audit;

    public NewsService(JdbcClient db, Clock clock, AdminAuditService audit) {
        this.db = db;
        this.clock = clock;
        this.audit = audit;
    }

    public PageResult<Article> feed(int page, int size) {
        Instant now = clock.instant();
        Timestamp at = Timestamp.from(now);
        long total = db.sql("SELECT COUNT(*) FROM news WHERE " + ACTIVE).params(at, at).query(Long.class).single();
        List<Article> items = db.sql("SELECT " + COLUMNS + " FROM news WHERE " + ACTIVE
                        + " ORDER BY publish_at DESC, id DESC LIMIT ? OFFSET ?")
                .params(at, at, size, (page - 1L) * size)
                .query(NewsService::mapRow).list().stream().map(NewsService::article).toList();
        return new PageResult<>(items, page, size, total);
    }

    public Article publicDetail(long id) {
        Timestamp at = Timestamp.from(clock.instant());
        return db.sql("SELECT " + COLUMNS + " FROM news WHERE id = ? AND " + ACTIVE)
                .params(id, at, at).query(NewsService::mapRow).optional().map(NewsService::article)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "NEWS_NOT_FOUND"));
    }

    public PageResult<Article> adminList(int page, int size) {
        long total = db.sql("SELECT COUNT(*) FROM news").query(Long.class).single();
        List<Article> items = db.sql("SELECT " + COLUMNS
                        + " FROM news ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?")
                .params(size, (page - 1L) * size)
                .query(NewsService::mapRow).list().stream().map(NewsService::article).toList();
        return new PageResult<>(items, page, size, total);
    }

    public Article adminDetail(long id) {
        return article(find(id));
    }

    @Transactional
    public Article create(UserView actor, Create input) {
        requireAdmin(actor);
        String title = title(input.title());
        String body = body(input.body());
        db.sql("INSERT INTO news(title, body, category, status, author_id) VALUES (?,?,?,'DRAFT',?)")
                .params(title, body, input.category().name(), Long.parseLong(actor.id())).update();
        long id = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        Row saved = find(id);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("changed", List.of("title", "body", "category", "status"));
        summary.put("after", snapshot(saved));
        audit.record(Long.parseLong(actor.id()), "NEWS_CREATE", "NEWS", id, summary);
        return article(saved);
    }

    @Transactional
    public Article patch(UserView actor, long id, Patch input) {
        requireAdmin(actor);
        if (input.isEmpty()) throw bad("EMPTY_PATCH");
        Row current = find(id);
        String title = input.isTitlePresent() ? title(input.getTitle()) : current.title();
        String body = input.isBodyPresent() ? body(input.getBody()) : current.body();
        if (input.isStatusPresent() && input.getStatus() == null) throw bad("INVALID_STATUS");
        Status status = input.isStatusPresent() ? input.getStatus() : Status.valueOf(current.status());
        Instant publishAt = input.isPublishAtPresent() ? input.getPublishAt() : current.publishAt();
        Instant expireAt = input.isExpireAtPresent() ? input.getExpireAt() : current.expireAt();
        if (status == Status.PUBLISHED && publishAt == null) throw bad("PUBLISH_TIME_REQUIRED");
        if (expireAt != null && (publishAt == null || !expireAt.isAfter(publishAt))) {
            throw bad("INVALID_PUBLISH_WINDOW");
        }
        db.sql("""
                        UPDATE news SET title = ?, body = ?, status = ?, publish_at = ?, expire_at = ?
                        WHERE id = ?
                        """)
                .params(title, body, status.name(), instant(publishAt), instant(expireAt), id).update();
        Row saved = find(id);
        String action = status == Status.PUBLISHED && !Status.PUBLISHED.name().equals(current.status())
                ? "NEWS_PUBLISH"
                : status == Status.WITHDRAWN && !Status.WITHDRAWN.name().equals(current.status())
                ? "NEWS_WITHDRAW" : "NEWS_UPDATE";
        Map<String, Object> before = snapshot(current);
        Map<String, Object> after = snapshot(saved);
        List<String> changed = new ArrayList<>();
        for (String key : before.keySet()) {
            if (!java.util.Objects.equals(before.get(key), after.get(key))) changed.add(key);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("changed", changed);
        summary.put("before", before);
        summary.put("after", after);
        audit.record(Long.parseLong(actor.id()), action, "NEWS", id, summary);
        return article(saved);
    }

    private Row find(long id) {
        return db.sql("SELECT " + COLUMNS + " FROM news WHERE id = ?").param(id)
                .query(NewsService::mapRow).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "NEWS_NOT_FOUND"));
    }

    private static Row mapRow(ResultSet rs, int row) throws SQLException {
        Timestamp publish = rs.getTimestamp("publish_at");
        Timestamp expire = rs.getTimestamp("expire_at");
        return new Row(rs.getLong("id"), rs.getString("title"), rs.getString("body"),
                rs.getString("category"), rs.getString("status"),
                publish == null ? null : publish.toInstant(), expire == null ? null : expire.toInstant(),
                rs.getLong("author_id"));
    }

    private static Article article(Row row) {
        return new Article(Long.toString(row.id()), row.title(), row.body(), row.category(), row.status(),
                row.publishAt(), row.expireAt());
    }

    private static Map<String, Object> snapshot(Row row) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("title", row.title());
        value.put("category", row.category());
        value.put("status", row.status());
        value.put("publishAt", row.publishAt() == null ? null : row.publishAt().toString());
        value.put("expireAt", row.expireAt() == null ? null : row.expireAt().toString());
        return value;
    }

    private static Timestamp instant(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static String title(String value) {
        if (value == null) throw bad("INVALID_TITLE");
        String text = value.strip();
        if (text.isEmpty() || text.length() > 120) throw bad("INVALID_TITLE");
        return text;
    }

    private static String body(String value) {
        if (value == null) throw bad("INVALID_BODY");
        String text = value.strip();
        if (text.isEmpty()) throw bad("INVALID_BODY");
        if (text.getBytes(StandardCharsets.UTF_8).length > 60_000) throw bad("INVALID_BODY");
        return text;
    }

    private static void requireAdmin(UserView actor) {
        if (actor == null || !"ADMIN".equals(actor.role())) {
            throw new ResponseStatusException(FORBIDDEN, "FORBIDDEN");
        }
    }

    private static ResponseStatusException bad(String code) {
        return new ResponseStatusException(BAD_REQUEST, code);
    }
}
