package com.driveflow.modules.user;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** M01 账号接口的入参约定。未声明的字段会被 Jackson 拒绝，角色和用户名不能由 PATCH 修改。 */
public final class AccountData {
    private AccountData() {}

    public record Register(@NotBlank @Size(max = 40) String username,
                           @NotBlank @Size(max = 72) String password,
                           @NotBlank @Size(max = 40) String nickname) {}

    public record Self(@Size(max = 40) String nickname, @Size(max = 24) String phone) {}

    public record AdminUserPatch(@Size(max = 40) String nickname, @Size(max = 24) String phone, String status) {}
}
