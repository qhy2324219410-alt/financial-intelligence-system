package com.rpa.financial_intelligence_system.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

/**
 * 基于 Redis 的安全状态服务：登录限流、JWT 黑名单、单会话绑定与在线状态。
 */
@Service
public class RedisSecurityService {

    private static final Logger log = LoggerFactory.getLogger(RedisSecurityService.class);

    private final StringRedisTemplate redis;

    public RedisSecurityService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 判断用户在当前 IP 下登录失败次数是否未超过 5 次。
     */
    public boolean loginAllowed(String username, String ip) {
        String key = "fis:login:fail:" + username + ":" + ip;
        String value = redis.opsForValue().get(key);
        return value == null || Integer.parseInt(value) < 5;
    }

    /**
     * 记录一次登录失败，首次失败时设置 10 分钟过期时间。
     */
    public void loginFailed(String username, String ip) {
        String key = "fis:login:fail:" + username + ":" + ip;
        Long count = redis.opsForValue().increment(key);
        if (count != null && count == 1) {
            redis.expire(key, Duration.ofMinutes(10));
        }
    }

    /**
     * 登录成功后清空失败计数。
     */
    public void loginSucceeded(String username, String ip) {
        redis.delete("fis:login:fail:" + username + ":" + ip);
    }

    /**
     * 将令牌摘要加入黑名单，TTL 为令牌剩余有效期。
     */
    public void blacklist(String token, Duration ttl) {
        redis.opsForValue().set("fis:jwt:blacklist:" + hash(token), "1", ttl);
    }

    /**
     * 判断令牌是否已被拉黑（已登出）。
     */
    public boolean blacklisted(String token) {
        return Boolean.TRUE.equals(redis.hasKey("fis:jwt:blacklist:" + hash(token)));
    }

    /**
     * 绑定用户当前唯一的会话令牌，实现单设备登录约束。
     */
    public void bindSingleSession(String username, String token, Duration ttl) {
        redis.opsForValue().set("fis:session:single:" + username, hash(token), ttl);
    }

    /**
     * 校验令牌是否为该用户当前有效的单会话令牌。
     */
    public boolean singleSessionValid(String username, String token) {
        String active = redis.opsForValue().get("fis:session:single:" + username);
        return active != null && active.equals(hash(token));
    }

    /**
     * 仅当令牌与当前绑定一致时清除单会话记录。
     */
    public void clearSingleSession(String username, String token) {
        String key = "fis:session:single:" + username;
        if (Objects.equals(redis.opsForValue().get(key), hash(token))) {
            redis.delete(key);
        }
    }

    /**
     * 将令牌摘要登记到用户的会话令牌集合。
     */
    public void registerSession(String username, String token, Duration ttl) {
        String key = "fis:session:tokens:" + username;
        redis.opsForSet().add(key, hash(token));
        redis.expire(key, ttl);
    }

    /**
     * 从用户会话集合中移除指定令牌。
     */
    public void unregisterSession(String username, String token) {
        redis.opsForSet().remove("fis:session:tokens:" + username, hash(token));
    }

    /**
     * 判断用户是否存在任一有效登录会话。
     */
    public boolean online(String username) {
        Long size = redis.opsForSet().size("fis:session:tokens:" + username);
        return size != null && size > 0;
    }

    /**
     * 强制用户全部设备退出：将所有会话令牌拉黑 7 天并清理集合，返回被清理的会话数。
     */
    public long forceLogout(String username) {
        String key = "fis:session:tokens:" + username;
        Set<String> tokens = redis.opsForSet().members(key);
        if (tokens == null) {
            tokens = Set.of();
        }
        tokens.forEach(x -> redis.opsForValue().set("fis:jwt:blacklist:" + x, "1", Duration.ofDays(7)));
        redis.delete(key);
        redis.delete("fis:session:single:" + username);
        log.info("强制用户下线完成 user={} 清理会话数={}", username, tokens.size());
        return tokens.size();
    }

    /**
     * 计算令牌的 SHA-256 摘要，避免在 Redis 中存储明文 JWT。
     */
    private String hash(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            log.error("计算令牌摘要失败: {}", e.getMessage(), e);
            throw new IllegalStateException(e);
        }
    }

}
