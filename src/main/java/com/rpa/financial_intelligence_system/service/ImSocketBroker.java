package com.rpa.financial_intelligence_system.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * WebSocket 消息代理：管理在线会话并支持按用户推送事件。
 */
@Service
public class ImSocketBroker extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ImSocketBroker.class);

    private final ObjectMapper mapper;
    private final Map<String, Set<WebSocketSession>> sessions = new ConcurrentHashMap<>();

    public ImSocketBroker(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 连接建立后绑定用户名，发送 CONNECTED 事件并登记到在线会话表。
     */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String user = (String) session.getAttributes().get("username");
        if (user == null) {
            log.warn("WebSocket 连接缺少用户名，拒绝连接 sessionId={}", session.getId());
            session.close(CloseStatus.NOT_ACCEPTABLE);
            return;
        }
        // 使用线程安全装饰器包装会话，限制缓冲区大小并串行化发送
        WebSocketSession safe = new ConcurrentWebSocketSessionDecorator(session, 10_000, 512 * 1024);
        session.getAttributes().put("safeSession", safe);
        sessions.computeIfAbsent(user, k -> ConcurrentHashMap.newKeySet()).add(safe);
        log.info("WebSocket 连接建立 user={} sessionId={}", user, session.getId());
        send(user, Map.of("event", "CONNECTED", "username", user));
    }

    /**
     * 处理客户端心跳 ping，回复 PONG。
     */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        if ("ping".equalsIgnoreCase(message.getPayload())) {
            try {
                session.sendMessage(new TextMessage("{\"event\":\"PONG\"}"));
            } catch (IOException e) {
                log.debug("回复 WebSocket PONG 失败 sessionId={}: {}", session.getId(), e.getMessage());
            }
        }
    }

    /**
     * 连接关闭后从在线会话表中移除。
     */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String user = (String) session.getAttributes().get("username");
        WebSocketSession safe = (WebSocketSession) session.getAttributes().get("safeSession");
        if (user != null && safe != null) {
            Set<WebSocketSession> set = sessions.get(user);
            if (set != null) {
                set.remove(safe);
                if (set.isEmpty()) {
                    sessions.remove(user);
                }
            }
        }
        log.info("WebSocket 连接关闭 user={} sessionId={} status={}", user, session.getId(), status);
    }

    /**
     * 传输异常时关闭连接。
     */
    @Override
    public void handleTransportError(WebSocketSession session, Throwable error) throws Exception {
        log.warn("WebSocket 传输异常 sessionId={} user={}: {}",
                session.getId(), session.getAttributes().get("username"), error.getMessage());
        if (session.isOpen()) {
            session.close(CloseStatus.SERVER_ERROR);
        }
    }

    /**
     * 向指定用户推送 JSON 事件，自动清理已失效的会话。
     */
    public void send(String username, Object payload) {
        Set<WebSocketSession> set = sessions.get(username);
        if (set == null) {
            return;
        }
        try {
            String json = mapper.writeValueAsString(payload);
            set.removeIf(s -> {
                try {
                    if (!s.isOpen()) {
                        return true;
                    }
                    s.sendMessage(new TextMessage(json));
                    return false;
                } catch (Exception e) {
                    log.debug("WebSocket 消息发送失败，移除会话 user={} sessionId={}: {}",
                            username, s.getId(), e.getMessage());
                    return true;
                }
            });
        } catch (Exception e) {
            log.warn("WebSocket 消息序列化或广播失败 user={}: {}", username, e.getMessage());
        }
    }

    /**
     * 向多个用户广播同一事件。
     */
    public void send(Collection<String> usernames, Object payload) {
        usernames.forEach(user -> send(user, payload));
    }

    /**
     * 判断用户当前是否有在线的 WebSocket 连接。
     */
    public boolean connected(String username) {
        return sessions.containsKey(username) && !sessions.get(username).isEmpty();
    }

}
