package com.rpa.financial_intelligence_system.controller;

import com.rpa.financial_intelligence_system.common.ApiResponse;
import com.rpa.financial_intelligence_system.security.JwtService;
import com.rpa.financial_intelligence_system.security.RequestLogFilter;
import com.rpa.financial_intelligence_system.service.AuditLogService;
import com.rpa.financial_intelligence_system.service.RedisSecurityService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 身份认证控制器：登录、登出与当前用户信息。
 */
@Tag(name = "身份认证")
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthenticationManager auth;
    private final JwtService jwt;
    private final JdbcClient jdbc;
    private final RedisSecurityService redis;
    private final AuditLogService logs;

    public AuthController(AuthenticationManager auth, JwtService jwt, JdbcClient jdbc,
                          RedisSecurityService redis, AuditLogService logs) {
        this.auth = auth;
        this.jwt = jwt;
        this.jdbc = jdbc;
        this.redis = redis;
        this.logs = logs;
    }

    /**
     * 登录请求体。
     */
    record Login(@NotBlank String username, @NotBlank String password) {
    }

    /**
     * 用户名密码登录：登录失败次数限制、签发 JWT、注册会话并记录日志。
     */
    @PostMapping("/login")
    ApiResponse<?> login(@Valid @RequestBody Login q, HttpServletRequest req) {
        String ip = clientIp(req);
        String agent = req.getHeader("User-Agent");
        if (!redis.loginAllowed(q.username(), ip)) {
            log.warn("登录被限流 user={} ip={} reason=失败次数过多", q.username(), ip);
            logs.login(q.username(), ip, agent, false, "登录失败次数过多");
            throw new IllegalArgumentException("登录失败次数过多，请 10 分钟后重试");
        }
        try {
            auth.authenticate(new UsernamePasswordAuthenticationToken(q.username(), q.password()));
            redis.loginSucceeded(q.username(), ip);
            String token = jwt.create(q.username());
            Duration ttl = Duration.ofSeconds(jwt.remainingSeconds(token));
            redis.registerSession(q.username(), token, ttl);
            // 普通用户仅允许单设备在线，超级管理员不受限制
            if (!isSuperAdmin(q.username())) {
                redis.bindSingleSession(q.username(), token, ttl);
            }
            MDC.put(RequestLogFilter.USER, q.username());
            log.info("用户登录成功 user={} ip={} ttl={}s", q.username(), ip, ttl.toSeconds());
            logs.login(q.username(), ip, agent, true, "登录成功");
            return ApiResponse.ok(Map.of("token", token, "user", profile(q.username())));
        } catch (AuthenticationException e) {
            redis.loginFailed(q.username(), ip);
            log.warn("用户登录失败 user={} ip={} reason=用户名或密码错误", q.username(), ip);
            logs.login(q.username(), ip, agent, false, "用户名或密码错误");
            throw new IllegalArgumentException("用户名或密码错误");
        }
    }

    /**
     * 登出：清理单会话绑定、会话令牌集合并将当前 JWT 加入黑名单。
     */
    @PostMapping("/logout")
    ApiResponse<?> logout(@RequestHeader("Authorization") String header) {
        String token = header.replaceFirst("^Bearer ", "");
        String username = jwt.parse(token);
        redis.clearSingleSession(username, token);
        redis.unregisterSession(username, token);
        redis.blacklist(token, Duration.ofSeconds(jwt.remainingSeconds(token)));
        log.info("用户登出成功 user={}", username);
        return ApiResponse.ok();
    }

    /**
     * 查询当前登录用户的完整资料、角色、权限及可见菜单。
     */
    @GetMapping("/me")
    ApiResponse<?> me(Authentication a) {
        return ApiResponse.ok(profile(a.getName()));
    }

    /**
     * 组装用户资料、角色编码、权限标识和菜单列表。
     */
    private Map<String, Object> profile(String username) {
        var user = new LinkedHashMap<>(jdbc.sql("SELECT u.id,u.username,u.nickname,u.email,u.phone,u.department_id,"
                        + "d.name department_name FROM sys_user u LEFT JOIN sys_department d ON d.id=u.department_id "
                        + "WHERE u.username=:u")
                .param("u", username).query().singleRow());
        user.put("roles", jdbc.sql("SELECT r.code FROM sys_role r JOIN sys_user_role ur ON ur.role_id=r.id "
                        + "JOIN sys_user u ON u.id=ur.user_id WHERE u.username=:u")
                .param("u", username).query(String.class).list());
        user.put("permissions", jdbc.sql("SELECT DISTINCT m.permission FROM sys_menu m "
                        + "JOIN sys_role_menu rm ON rm.menu_id=m.id JOIN sys_user_role ur ON ur.role_id=rm.role_id "
                        + "JOIN sys_user u ON u.id=ur.user_id WHERE u.username=:u AND m.permission IS NOT NULL")
                .param("u", username).query(String.class).list());
        user.put("menus", jdbc.sql("SELECT DISTINCT m.id,m.parent_id,m.name,m.path,m.icon,m.type,m.sort_order "
                        + "FROM sys_menu m JOIN sys_role_menu rm ON rm.menu_id=m.id "
                        + "JOIN sys_user_role ur ON ur.role_id=rm.role_id JOIN sys_user u ON u.id=ur.user_id "
                        + "WHERE u.username=:u AND m.visible ORDER BY m.sort_order")
                .param("u", username).query().listOfRows());
        return user;
    }

    /**
     * 获取客户端真实 IP，优先读取 X-Forwarded-For。
     */
    private String clientIp(HttpServletRequest req) {
        String x = req.getHeader("X-Forwarded-For");
        return x == null ? req.getRemoteAddr() : x.split(",")[0].trim();
    }

    /**
     * 判断用户是否拥有超级管理员角色。
     */
    private boolean isSuperAdmin(String username) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM sys_role r JOIN sys_user_role ur ON ur.role_id=r.id "
                        + "JOIN sys_user u ON u.id=ur.user_id WHERE u.username=:u AND r.code='SUPER_ADMIN')")
                .param("u", username).query(Boolean.class).single();
    }

}
