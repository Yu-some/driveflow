package com.driveflow.modules.news;

import com.driveflow.common.ApiResponse;
import com.driveflow.common.PageResult;
import com.driveflow.modules.news.NewsData.Article;
import com.driveflow.modules.news.NewsData.Create;
import com.driveflow.modules.news.NewsData.Patch;
import com.driveflow.modules.user.entity.Account.UserView;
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
public class NewsController {
    private static final Set<String> FILTERS = Set.of("page", "size");
    private final NewsService news;

    public NewsController(NewsService news) {
        this.news = news;
    }

    @GetMapping("/api/v1/news")
    public ApiResponse<PageResult<Article>> feed(@RequestParam Map<String, String> params,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        requireKnownFilters(params);
        return ApiResponse.ok(news.feed(page, size));
    }

    @GetMapping("/api/v1/news/{id}")
    public ApiResponse<Article> publicDetail(@PathVariable long id) {
        return ApiResponse.ok(news.publicDetail(id));
    }

    @GetMapping("/api/v1/admin/news")
    public ApiResponse<PageResult<Article>> adminList(@RequestParam Map<String, String> params,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        requireKnownFilters(params);
        return ApiResponse.ok(news.adminList(page, size));
    }

    @GetMapping("/api/v1/admin/news/{id}")
    public ApiResponse<Article> adminDetail(@PathVariable long id) {
        return ApiResponse.ok(news.adminDetail(id));
    }

    @PostMapping("/api/v1/admin/news")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Article> create(@AuthenticationPrincipal UserView actor, @Valid @RequestBody Create input) {
        return ApiResponse.ok(news.create(actor, input));
    }

    @PatchMapping("/api/v1/admin/news/{id}")
    public ApiResponse<Article> patch(@AuthenticationPrincipal UserView actor, @PathVariable long id,
                                      @Valid @RequestBody Patch input) {
        return ApiResponse.ok(news.patch(actor, id, input));
    }

    private static void requireKnownFilters(Map<String, String> params) {
        if (!FILTERS.containsAll(params.keySet())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_FILTER");
        }
    }
}
