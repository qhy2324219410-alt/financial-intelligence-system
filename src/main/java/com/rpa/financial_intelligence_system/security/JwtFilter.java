package com.rpa.financial_intelligence_system.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rpa.financial_intelligence_system.common.ApiResponse;
import com.rpa.financial_intelligence_system.service.RedisSecurityService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * JWT 认证过滤器：解析 Authorization 头并完成用户认证、黑名单及单会话校验。
 */
@Component
public class JwtFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtFilter.class);

    private final JwtService jwt;
    private final UserPrincipalService users;
    private final RedisSecurityService redis;
    private final ObjectMapper mapper;

    public JwtFilter(JwtService jwt, UserPrincipalService users, RedisSecurityService redis, ObjectMapper mapper) {
        this.jwt = jwt;
        this.users = users;
        this.redis = redis;
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        var header = req.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            try {
                var token = header.substring(7);
                // 已登出的令牌直接放行，由后续鉴权环节拒绝
                if (redis.blacklisted(token)) {
                    log.debug("令牌已登出（黑名单），按匿名请求处理 uri={}", req.getRequestURI());
                    chain.doFilter(req, res);
                    return;
                }
                String username = jwt.parse(token);
                var user = users.loadUserByUsername(username);
                boolean admin = user.getAuthorities().stream()
                        .anyMatch(x -> x.getAuthority().equals("ROLE_SUPER_ADMIN"));
                // 普通用户只允许一个有效会话，防止账号在多设备同时登录
                if (!admin && !redis.singleSessionValid(username, token)) {
                    log.warn("账号已在其他设备登录，拒绝访问 user={} uri={}", username, req.getRequestURI());
                    res.setStatus(401);
                    res.setContentType("application/json;charset=UTF-8");
                    mapper.writeValue(res.getWriter(),
                            new ApiResponse<>(401, "账号已在其他设备登录，请重新登录", null));
                    return;
                }
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
                req.setAttribute(RequestLogFilter.USER_ATTR, username);
                MDC.put(RequestLogFilter.USER, username);
                log.debug("JWT 认证成功 user={} uri={}", username, req.getRequestURI());
            } catch (Exception e) {
                // 令牌无效或解析失败时不设置认证信息，交由后续过滤器返回 401
                log.debug("JWT 解析或认证失败，按匿名请求继续处理 uri={} reason={}",
                        req.getRequestURI(), e.getMessage());
            }
        }
        chain.doFilter(req, res);
    }

}
