package com.driveflow.modules.user.mapper;

import com.driveflow.modules.user.entity.Account;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AccountMapper {
    String COLUMNS = "id, username, password_hash, nickname, role, status, token_version";

    @Select("SELECT " + COLUMNS + " FROM user_account WHERE username = #{username}")
    Account findByName(String username);

    @Select("SELECT " + COLUMNS + " FROM user_account WHERE id = #{id}")
    Account findById(long id);

    @Update("UPDATE user_account SET token_version = token_version + 1 WHERE id = #{id}")
    void invalidateSessions(long id);
}
