package com.driveflow.modules.news;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;

/** M02 资讯与活动的入参和出参。状态和分类均为文档约定的枚举。 */
public final class NewsData {
    private NewsData() {}

    public enum Category { NEWS, PROMOTION }
    public enum Status { DRAFT, PUBLISHED, WITHDRAWN }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Article(String id, String title, String body, String category, String status,
                          Instant publishAt, Instant expireAt) {}

    public record Create(@NotBlank @Size(max = 120) String title, @NotBlank String body,
                         @NotNull Category category) {}

    /**
     * 未传的字段保持原值；传了就必须落在合法范围。
     * 用显式存在标记区分“未传”与“显式传 null”，从而允许清除可选的到期时间。
     */
    public static final class Patch {
        private String title;
        private String body;
        private Status status;
        private Instant publishAt;
        private Instant expireAt;
        private boolean titlePresent;
        private boolean bodyPresent;
        private boolean statusPresent;
        private boolean publishAtPresent;
        private boolean expireAtPresent;

        @JsonSetter("title")
        public void setTitle(String title) {
            this.title = title;
            this.titlePresent = true;
        }

        @JsonSetter("body")
        public void setBody(String body) {
            this.body = body;
            this.bodyPresent = true;
        }

        @JsonSetter("status")
        public void setStatus(Status status) {
            this.status = status;
            this.statusPresent = true;
        }

        @JsonSetter("publishAt")
        public void setPublishAt(Instant publishAt) {
            this.publishAt = publishAt;
            this.publishAtPresent = true;
        }

        @JsonSetter("expireAt")
        public void setExpireAt(Instant expireAt) {
            this.expireAt = expireAt;
            this.expireAtPresent = true;
        }

        @Size(max = 120)
        public String getTitle() {
            return title;
        }

        public String getBody() {
            return body;
        }

        public Status getStatus() {
            return status;
        }

        public Instant getPublishAt() {
            return publishAt;
        }

        public Instant getExpireAt() {
            return expireAt;
        }

        public boolean isTitlePresent() {
            return titlePresent;
        }

        public boolean isBodyPresent() {
            return bodyPresent;
        }

        public boolean isStatusPresent() {
            return statusPresent;
        }

        public boolean isPublishAtPresent() {
            return publishAtPresent;
        }

        public boolean isExpireAtPresent() {
            return expireAtPresent;
        }

        public boolean isEmpty() {
            return !titlePresent && !bodyPresent && !statusPresent && !publishAtPresent && !expireAtPresent;
        }
    }

    public record Row(long id, String title, String body, String category, String status,
                      Instant publishAt, Instant expireAt, long authorId) {}
}
