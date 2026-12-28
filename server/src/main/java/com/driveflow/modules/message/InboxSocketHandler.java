package com.driveflow.modules.message;

import com.driveflow.modules.user.entity.Account;
import com.driveflow.modules.user.mapper.AccountMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 站内信刷新提示连接。握手 URL 不携带令牌；连接建立后客户端必须在 15 秒内通过首条 AUTH 消息提交
 * 访问令牌，服务端按与 HTTP 相同的规则逐次核验账号状态和会话版本。认证前不会收到任何业务提示。
 */
@Component
public class InboxSocketHandler extends TextWebSocketHandler {
    private static final Logger LOG = LoggerFactory.getLogger(InboxSocketHandler.class);
    private static final String USER = "inboxUser";
    private final JwtDecoder decoder;
    private final AccountMapper accounts;
    private final MessagePushService push;
    private final ObjectMapper json;

    public InboxSocketHandler(JwtDecoder decoder, AccountMapper accounts, MessagePushService push, ObjectMapper json) {
        this.decoder = decoder;
        this.accounts = accounts;
        this.push = push;
        this.json = json;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        CompletableFuture.delayedExecutor(15, TimeUnit.SECONDS).execute(() -> {
            if (session.isOpen() && session.getAttributes().get(USER) == null) {
                try {
                    session.close(new CloseStatus(1008, "AUTH_REQUIRED"));
                } catch (Exception ex) {
                    LOG.debug("关闭未认证站内信连接失败 {}", ex.getMessage());
                }
            }
        });
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        if (message.getPayloadLength() > 8192) {
            session.close(new CloseStatus(1009, "MESSAGE_TOO_LARGE"));
            return;
        }
        JsonNode node;
        try {
            node = json.readTree(message.getPayload());
        } catch (Exception ex) {
            session.close(new CloseStatus(1008, "BAD_MESSAGE"));
            return;
        }
        String type = node.path("type").asText("");
        if ("PING".equals(type)) {
            send(session, Map.of("type", "PONG"));
            return;
        }
        if (!"AUTH".equals(type)) {
            send(session, Map.of("type", "AUTH_REQUIRED"));
            return;
        }
        if (session.getAttributes().get(USER) != null) return;
        String token = node.path("token").asText("");
        try {
            Jwt jwt = decoder.decode(token);
            Account account = accounts.findById(Long.parseLong(jwt.getSubject()));
            Number version = jwt.getClaim("version");
            if (account == null || !"ACTIVE".equals(account.status()) || version == null
                    || version.intValue() != account.tokenVersion()) {
                throw new IllegalArgumentException("账号不可用或会话失效");
            }
            long userId = account.id();
            session.getAttributes().put(USER, userId);
            // 先通知客户端就绪，再登记推送。客户端收到 READY 会立即补查一次未读，避免漏掉认证期间的通知。
            send(session, Map.of("type", "READY"));
            push.register(userId, session);
        } catch (Exception ex) {
            LOG.debug("站内信连接认证失败: {}", ex.getMessage());
            send(session, Map.of("type", "AUTH_FAILED"));
            if (session.isOpen()) session.close(new CloseStatus(1008, "UNAUTHORIZED"));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Object userId = session.getAttributes().get(USER);
        if (userId instanceof Long id) push.unregister(id, session.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        LOG.debug("站内信连接传输错误: {}", exception.getMessage());
        if (session.isOpen()) session.close(CloseStatus.SERVER_ERROR);
    }

    private void send(WebSocketSession session, Object payload) throws Exception {
        String text = json.writeValueAsString(payload);
        synchronized (session) {
            if (session.isOpen()) session.sendMessage(new TextMessage(text));
        }
    }
}
