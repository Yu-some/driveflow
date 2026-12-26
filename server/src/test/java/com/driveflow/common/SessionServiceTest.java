package com.driveflow.common;

import com.driveflow.modules.user.entity.Account;
import com.driveflow.modules.user.mapper.AccountMapper;
import com.driveflow.modules.user.service.SessionService;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionServiceTest {
    @Test
    void disabledAndUnknownAccountsCannotGetTokens() {
        var accounts = mock(AccountMapper.class);
        var encoder = mock(JwtEncoder.class);
        var passwords = new BCryptPasswordEncoder(4);
        var service = new SessionService(accounts, encoder, passwords, Clock.systemUTC());
        when(accounts.findByName("disabled")).thenReturn(new Account(1, "disabled",
                passwords.encode("fixture"), "测试用户", "USER", "DISABLED", 1));
        for (String name : new String[]{"disabled", "unknown"}) {
            var error = assertThrows(ResponseStatusException.class, () -> service.login(name, "fixture"));
            assertEquals(401, error.getStatusCode().value());
        }
        verifyNoInteractions(encoder);
    }
}
