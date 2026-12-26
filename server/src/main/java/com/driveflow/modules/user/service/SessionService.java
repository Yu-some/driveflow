package com.driveflow.modules.user.service;

import com.driveflow.modules.user.entity.Account;
import com.driveflow.modules.user.mapper.AccountMapper;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;

@Service
public class SessionService {
    private final AccountMapper accounts;
    private final JwtEncoder encoder;
    private final PasswordEncoder passwords;
    private final Clock clock;
    private final String dummyHash;

    public SessionService(AccountMapper accounts, JwtEncoder encoder, PasswordEncoder passwords, Clock clock) {
        this.accounts = accounts;
        this.encoder = encoder;
        this.passwords = passwords;
        this.clock = clock;
        this.dummyHash = passwords.encode(java.util.UUID.randomUUID().toString());
    }

    public record Session(String accessToken, Instant expiresAt, Account.UserView user) {}

    public Session login(String username, String password) {
        Account account = accounts.findByName(username.strip());
        if (password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72
                || !passwords.matches(password, account == null ? dummyHash : account.passwordHash())
                || account == null || !"ACTIVE".equals(account.status())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "LOGIN_FAILED");
        }
        Instant now = clock.instant();
        Instant expires = now.plusSeconds(1800);
        var claims = JwtClaimsSet.builder().issuer("driveflow").subject(Long.toString(account.id()))
                .issuedAt(now).expiresAt(expires).claim("version", account.tokenVersion()).build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new Session(token, expires, account.view());
    }

    public void logout(String id) {
        accounts.invalidateSessions(Long.parseLong(id));
    }
}
