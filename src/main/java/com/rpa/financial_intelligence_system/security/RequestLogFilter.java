package com.rpa.financial_intelligence_system.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 全局请求日志过滤器：为每个请求生成 requestId 写入 MDC，并在请求结束时记录
 * 请求方法、路径、状态码、耗时、用户、客户端 IP 及未处理异常。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLogFilter extends OncePerRequestFilter {

    /** 放入请求属性与 MDC 中的用户名字段。 */
    public static final String USER_ATTR = "app.username";
    /** MDC 中的请求链路 ID 字段。 */
    public static final String REQUEST_ID = "requestId";
    /** MDC 中的当前用户字段。 */
    public static final String USER = "user";

    private static final Logger log = LoggerFactory.getLogger(RequestLogFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String requestId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long start = System.currentTimeMillis();
        MDC.put(REQUEST_ID, requestId);
        Exception error = null;
        try {
            chain.doFilter(req, res);
        } catch (Exception e) {
            error = e;
            throw e;
        } finally {
            long cost = System.currentTimeMillis() - start;
            String user = resolveUser(req);
            if (user != null) {
                MDC.put(USER, user);
            }
            String method = req.getMethod();
            // 不记录 query string，避免 WebSocket token 等敏感参数落入日志
            String uri = req.getRequestURI();
            int status = res.getStatus();
            String ip = clientIp(req);
            String displayUser = user == null ? "anonymous" : user;
            if (error != null) {
                log.error("请求异常 method={} uri={} status={} cost={}ms user={} ip={} error={}",
                        method, uri, status, cost, displayUser, ip, error.getMessage(), error);
            } else if (status >= 500) {
                log.error("请求处理失败 method={} uri={} status={} cost={}ms user={} ip={}",
                        method, uri, status, cost, displayUser, ip);
            } else if (status >= 400) {
                log.warn("请求返回错误 method={} uri={} status={} cost={}ms user={} ip={}",
                        method, uri, status, cost, displayUser, ip);
            } else {
                log.info("请求完成 method={} uri={} status={} cost={}ms user={} ip={}",
                        method, uri, status, cost, displayUser, ip);
            }
            MDC.remove(REQUEST_ID);
            MDC.remove(USER);
        }
    }

    /** 优先取 JwtFilter/登录接口写入的用户信息，其次取 MDC 与容器 Principal。 */
    private String resolveUser(HttpServletRequest req) {
        Object attr = req.getAttribute(USER_ATTR);
        if (attr != null) {
            return String.valueOf(attr);
        }
        String mdcUser = MDC.get(USER);
        if (mdcUser != null && !mdcUser.isBlank()) {
            return mdcUser;
        }
        return req.getUserPrincipal() == null ? null : req.getUserPrincipal().getName();
    }

    /** 获取客户端 IP，优先读取反向代理透传的 X-Forwarded-For。 */
    private String clientIp(HttpServletRequest req) {
        String x = req.getHeader("X-Forwarded-For");
        return x == null || x.isBlank() ? req.getRemoteAddr() : x.split(",")[0].trim();
    }

}

