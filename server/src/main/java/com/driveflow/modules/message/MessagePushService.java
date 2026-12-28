package com.driveflow.modules.message;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * E04 / F09 的实时刷新提示。只推送“有新消息”的提示，不携带正文；
 * 数据以数据库中的 notification 为准。事务提交后才推送，提交失败或回滚不会触发。
 */
@Service
public class MessagePushService {
    private static final Logger LOG = LoggerFactory.getLogger(MessagePushService.class);
    private static final String INBOX_CHANGED = "{\"type\":\"INBOX_CHANGED\"}";

    private final Map<Long, Map<String, WebSocketSession>> sessions = new ConcurrentHashMap<>();
    private final ObjectMapper json;

    public MessagePushService(ObjectMapper json) {
        this.json = json;
    }

    public void register(long userId, WebSocketSession session) {
        sessions.computeIfAbsent(userId, ignored -> new ConcurrentHashMap<>()).put(session.getId(), session);
    }

    public void unregister(long userId, String sessionId) {
        Map<String, WebSocketSession> owned = sessions.get(userId);
        if (owned == null) return;
        owned.remove(sessionId);
        if (owned.isEmpty()) sessions.remove(userId, owned);
    }

    public int connectedSessions(long userId) {
        Map<String, WebSocketSession> owned = sessions.get(userId);
        return owned == null ? 0 : owned.size();
    }

    /** 在业务事务内调用：提交成功后向该收件人的已认证连接发送刷新提示。 */
    public void afterCommit(long recipientId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    inboxChanged(recipientId);
                }
            });
        } else {
            inboxChanged(recipientId);
        }
    }

    /** 推送失败不影响已经提交的事务，客户端仍会在下次轮询或重连时补读未读。 */
    public void inboxChanged(long recipientId) {
        Map<String, WebSocketSession> owned = sessions.get(recipientId);
        if (owned == null || owned.isEmpty()) return;
        for (WebSocketSession session : owned.values()) {
            try {
                synchronized (session) {
                    if (session.isOpen()) session.sendMessage(new TextMessage(INBOX_CHANGED));
                }
            } catch (Exception ex) {
                LOG.debug("站内信刷新提示发送失败 recipient={} session={}: {}", recipientId, session.getId(),
                        ex.getMessage());
            }
        }
    }

    /** 供测试或诊断查看当前在线订阅数。 */
    public int totalConnections() {
        return sessions.values().stream().mapToInt(Map::size).sum();
    }

    public ObjectMapper json() {
        return json;
    }
}
