package com.driveflow.modules.news;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.OrderData.Page;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.time.Instant;
import java.sql.Timestamp;

@RestController
public class NewsFeed {
    private final JdbcClient db;
    private final Clock clock;

    public NewsFeed(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Article(String id, String title, String body, String category, String status,
                          Instant publishAt, Instant expireAt) {}

    @GetMapping("/api/v1/news")
    public ApiResponse<Page<Article>> feed(@RequestParam(defaultValue = "1") @Min(1) int page,
                                           @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        var now = Timestamp.from(clock.instant());
        String from = " FROM news WHERE status='PUBLISHED' AND publish_at<=? AND (expire_at IS NULL OR expire_at>?)";
        var items = db.sql("SELECT id,title,body,category,status,publish_at,expire_at" + from
                        + " ORDER BY publish_at DESC,id DESC LIMIT ? OFFSET ?")
                .params(now, now, size, (page - 1L) * size).query((rs,n) -> {
                    var end = rs.getTimestamp("expire_at");
                    return new Article(rs.getString("id"), rs.getString("title"), rs.getString("body"),
                            rs.getString("category"), rs.getString("status"), rs.getTimestamp("publish_at").toInstant(),
                            end == null ? null : end.toInstant());
                }).list();
        long total = db.sql("SELECT COUNT(*)" + from).params(now, now).query(Long.class).single();
        return ApiResponse.ok(new Page<>(items, page, size, total));
    }
}
