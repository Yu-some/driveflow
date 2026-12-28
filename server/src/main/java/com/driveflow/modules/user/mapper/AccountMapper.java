package com.driveflow.modules.user.mapper;

import com.driveflow.modules.user.entity.Account;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AccountMapper {
    String COLUMNS = "id, username, password_hash, nickname, phone, role, status, token_version, store_id";

    @Select("SELECT " + COLUMNS + " FROM user_account WHERE username = #{username}")
    Account findByName(String username);

    @Select("SELECT " + COLUMNS + " FROM user_account WHERE id = #{id}")
    Account findById(long id);

    /** 管理资料变更与本人资料修改都在事务内先锁账号行，避免并发覆盖及重复累计会话版本。 */
    @Select("SELECT " + COLUMNS + " FROM user_account WHERE id = #{id} FOR UPDATE")
    Account findByIdForUpdate(long id);

    @Update("UPDATE user_account SET token_version = token_version + 1 WHERE id = #{id}")
    void invalidateSessions(long id);
}
