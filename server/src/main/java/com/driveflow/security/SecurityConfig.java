package com.driveflow.security;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.user.entity.Account;
import com.driveflow.modules.user.mapper.AccountMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

@Configuration
public class SecurityConfig {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    SecretKey signingKey(@Value("${driveflow.jwt-secret}") String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) throw new IllegalArgumentException("JWT_SECRET 至少需要 32 字节");
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder encoder(SecretKey key) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(key));
    }

    @Bean
    JwtDecoder decoder(SecretKey key) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer("driveflow"));
        return decoder;
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, AccountMapper accounts, ObjectMapper json) throws Exception {
        AuthenticationEntryPoint unauthorized = (req, res, ex) ->
                error(json, res, 401, "UNAUTHORIZED", "请重新登录");
        AccessDeniedHandler forbidden = (req, res, ex) ->
                error(json, res, 403, "FORBIDDEN", "需要管理员权限");
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/api/v1/health", "/api/v1/stores").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/news", "/api/v1/news/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/files/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/messages/stream").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/register").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/files").hasAnyRole("ADMIN", "BRANCH")
                        .requestMatchers("/api/v1/admin/tasks", "/api/v1/admin/orders/**", "/api/v1/admin/vehicles/**",
                                "/api/v1/admin/transfers", "/api/v1/admin/returns", "/api/v1/admin/network",
                                "/api/v1/admin/transfer-requests", "/api/v1/admin/transfer-requests/**",
                                "/api/v1/admin/statistics/stores", "/api/v1/admin/service-requests",
                                "/api/v1/admin/service-requests/**", "/api/v1/admin/self-returns",
                                "/api/v1/admin/after-rental-cases")
                            .hasAnyRole("ADMIN", "BRANCH")
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .oauth2ResourceServer(o -> o.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler(forbidden).jwt(j -> j.jwtAuthenticationConverter(jwt -> {
                            Account account = accounts.findById(Long.parseLong(jwt.getSubject()));
                            Number version = jwt.getClaim("version");
                            if (account == null || !"ACTIVE".equals(account.status()) || version == null
                                    || version.intValue() != account.tokenVersion()) {
                                throw new InvalidBearerTokenException("会话失效");
                            }
                            return UsernamePasswordAuthenticationToken.authenticated(account.view(), null,
                                    List.of(new SimpleGrantedAuthority(account.storeId() == null ? "ROLE_" + account.role() : "ROLE_BRANCH")));
                        })))
                .build();
    }

    private static void error(ObjectMapper json, HttpServletResponse res, int status, String code, String msg)
            throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        json.writeValue(res.getOutputStream(), ApiResponse.error(code, msg));
    }
}
