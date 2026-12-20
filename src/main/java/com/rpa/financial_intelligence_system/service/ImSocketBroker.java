package com.rpa.financial_intelligence_system.service;

import com.fasterxml.jackson.databind.ObjectMapper;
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
            session.close(CloseStatus.NOT_ACCEPTABLE);
            return;
        }
        // 使用线程安全装饰器包装会话，限制缓冲区大小并串行化发送
        WebSocketSession safe = new ConcurrentWebSocketSessionDecorator(session, 10_000, 512 * 1024);
        session.getAttributes().put("safeSession", safe);
        sessions.computeIfAbsent(user, k -> ConcurrentHashMap.newKeySet()).add(safe);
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
            } catch (IOException ignored) {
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
    }

    /**
     * 传输异常时关闭连接。
     */
    @Override
    public void handleTransportError(WebSocketSession session, Throwable error) throws Exception {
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
                    return true;
                }
            });
        } catch (Exception ignored) {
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
