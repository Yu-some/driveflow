package com.driveflow.modules.user.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

public record Account(long id, String username, @JsonIgnore String passwordHash, String nickname,
                      String phone, String role, String status, int tokenVersion, Long storeId) {
    public Account(long id, String username, String passwordHash, String nickname, String phone,
                   String role, String status, int tokenVersion) {
        this(id, username, passwordHash, nickname, phone, role, status, tokenVersion, null);
    }
    /** 兼容只构造旧字段的调用与测试，电话按空处理。 */
    public Account(long id, String username, String passwordHash, String nickname,
                   String role, String status, int tokenVersion) {
        this(id, username, passwordHash, nickname, null, role, status, tokenVersion);
    }

    public UserView view() {
        return new UserView(Long.toString(id), username, nickname, phone, role, status, storeId);
    }

    /** 对外用户资料，不包含密码摘要和会话版本。phone 为空时省略该字段。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UserView(String id, String username, String nickname, String phone, String role, String status, Long storeId) {
        public UserView(String id, String username, String nickname, String phone, String role, String status) {
            this(id, username, nickname, phone, role, status, null);
        }
        public void requireStore(long target) {
            if (!"ADMIN".equals(role) || (storeId != null && storeId != target)) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN");
            }
        }
        /** 兼容旧调用方的五参数构造，phone 为空。 */
        public UserView(String id, String username, String nickname, String role, String status) {
            this(id, username, nickname, null, role, status);
        }
    }
}
