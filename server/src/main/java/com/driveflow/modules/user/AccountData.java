package com.driveflow.modules.user;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** M01 账号接口的入参约定。未声明的字段会被 Jackson 拒绝，角色和用户名不能由 PATCH 修改。 */
public final class AccountData {
    private AccountData() {}

    /** 普通用户注册以 11 位手机号为账号（username），服务层会同时写入 phone。 */
    public record Register(@NotBlank @Size(max = 40) String username,
                           @NotBlank @Size(max = 72) String password,
                           @NotBlank @Size(max = 40) String nickname) {}

    public record Self(@Size(max = 40) String nickname, @Size(max = 24) String phone) {}

    public record AdminUserPatch(@Size(max = 40) String nickname, @Size(max = 24) String phone, String status) {}
}
