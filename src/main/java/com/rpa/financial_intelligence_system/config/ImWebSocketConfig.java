package com.rpa.financial_intelligence_system.config;

import com.rpa.financial_intelligence_system.security.JwtService;
import com.rpa.financial_intelligence_system.service.ImSocketBroker;
import com.rpa.financial_intelligence_system.service.RedisSecurityService;
import org.springframework.context.annotation.Configuration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * 即时通讯 WebSocket 配置，注册聊天端点并校验握手令牌。
 */
@Configuration
@EnableWebSocket
public class ImWebSocketConfig implements WebSocketConfigurer {

    private static final Logger log = LoggerFactory.getLogger(ImWebSocketConfig.class);

    private final ImSocketBroker broker;
    private final JwtService jwt;
    private final RedisSecurityService redis;
    private final JdbcClient jdbc;

    public ImWebSocketConfig(ImSocketBroker broker, JwtService jwt, RedisSecurityService redis, JdbcClient jdbc) {
        this.broker = broker;
        this.jwt = jwt;
        this.redis = redis;
        this.jdbc = jdbc;
    }

    /**
     * 注册 /ws/chat 端点，并挂载鉴权握手拦截器。
     */
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(broker, "/ws/chat")
                .addInterceptors(new AuthHandshake())
                .setAllowedOriginPatterns("*");
    }

    /**
     * WebSocket 握手拦截器：从查询参数读取 JWT 并校验黑名单与单会话约束。
     */
    private class AuthHandshake implements HandshakeInterceptor {

        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler handler, Map<String, Object> attributes) {
            try {
                String token = UriComponentsBuilder.fromUri(request.getURI()).build()
                        .getQueryParams().getFirst("token");
                if (token == null || redis.blacklisted(token)) {
                    log.warn("WebSocket 握手被拒绝：令牌缺失或已失效 uri={}", request.getURI().getPath());
                    return false;
                }
                String username = jwt.parse(token);
                // 超级管理员允许多端登录，普通用户受单会话约束
                boolean admin = jdbc.sql("SELECT EXISTS(SELECT 1 FROM sys_role r JOIN sys_user_role ur ON ur.role_id=r.id "
                                + "JOIN sys_user u ON u.id=ur.user_id WHERE u.username=:u AND r.code='SUPER_ADMIN')")
                        .param("u", username).query(Boolean.class).single();
                if (!admin && !redis.singleSessionValid(username, token)) {
                    log.warn("WebSocket 握手被拒绝：账号已在其他设备登录 user={}", username);
                    return false;
                }
                attributes.put("username", username);
                log.debug("WebSocket 握手认证通过 user={}", username);
                return true;
            } catch (Exception e) {
                log.warn("WebSocket 握手认证异常 uri={}: {}", request.getURI().getPath(), e.getMessage());
                return false;
            }
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Exception exception) {
        }

    }

}
