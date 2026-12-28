package com.driveflow.modules.message;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/** 仅注册站内信的刷新提示连接，业务数据仍走 HTTP 接口和数据库。 */
@Configuration
@EnableWebSocket
public class InboxWebSocketConfig implements WebSocketConfigurer {
    private final InboxSocketHandler handler;

    public InboxWebSocketConfig(InboxSocketHandler handler) {
        this.handler = handler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/api/v1/messages/stream").setAllowedOriginPatterns("*");
    }
}
