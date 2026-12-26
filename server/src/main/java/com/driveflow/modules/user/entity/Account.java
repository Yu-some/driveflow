package com.driveflow.modules.user.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;

public record Account(long id, String username, @JsonIgnore String passwordHash, String nickname,
                      String role, String status, int tokenVersion) {
    public UserView view() {
        return new UserView(Long.toString(id), username, nickname, role, status);
    }

    public record UserView(String id, String username, String nickname, String role, String status) {}
}
