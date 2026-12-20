package com.rpa.financial_intelligence_system.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rpa.financial_intelligence_system.common.ApiResponse;
import com.rpa.financial_intelligence_system.security.JwtFilter;
import jakarta.servlet.DispatcherType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

/**
 * Spring Security 安全配置：无状态 JWT 认证、CORS 与方法级权限控制。
 */
@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    /**
     * 使用 BCrypt 对用户密码进行不可逆加密。
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 暴露认证管理器，供登录接口手动触发认证。
     */
    @Bean
    AuthenticationManager authenticationManager(AuthenticationConfiguration c) throws Exception {
        return c.getAuthenticationManager();
    }

    /**
     * 允许本地开发端口跨域访问。
     */
    @Bean
    CorsConfigurationSource cors() {
        var c = new CorsConfiguration();
        c.setAllowedOriginPatterns(List.of("http://localhost:*", "http://127.0.0.1:*"));
        c.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        c.setAllowedHeaders(List.of("*"));
        var s = new UrlBasedCorsConfigurationSource();
        s.registerCorsConfiguration("/**", c);
        return s;
    }

    /**
     * 安全过滤链：关闭 CSRF、启用 CORS、会话保持无状态，并在用户名密码过滤器前加入 JWT 过滤器。
     */
    @Bean
    SecurityFilterChain chain(HttpSecurity h, JwtFilter filter, ObjectMapper mapper) throws Exception {
        return h
                .csrf(x -> x.disable())
                .cors(x -> {
                })
                .sessionManagement(x -> x.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(x -> x
                        // 异步与错误分发不做拦截，避免 SSE 等场景被误判为未认证
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers("/api/auth/login", "/ws/chat", "/actuator/health",
                                "/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").permitAll()
                        .anyRequest().authenticated())
                // 未登录或登录过期时记录日志并返回统一的 JSON 401 响应
                .exceptionHandling(x -> x
                        .authenticationEntryPoint((q, r, e) -> {
                            log.warn("未认证访问被拒绝 method={} uri={} reason={}",
                                    q.getMethod(), q.getRequestURI(), e.getMessage());
                            r.setStatus(401);
                            r.setContentType("application/json;charset=UTF-8");
                            mapper.writeValue(r.getWriter(), new ApiResponse<>(401, "登录已过期", null));
                        })
                        .accessDeniedHandler((q, r, e) -> {
                            log.warn("无权限访问被拒绝 method={} uri={} user={} reason={}",
                                    q.getMethod(), q.getRequestURI(), q.getRemoteUser(), e.getMessage());
                            r.setStatus(403);
                            r.setContentType("application/json;charset=UTF-8");
                            mapper.writeValue(r.getWriter(), new ApiResponse<>(403, "无权执行此操作", null));
                        }))
                .addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

}
