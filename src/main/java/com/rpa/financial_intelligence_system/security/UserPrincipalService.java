package com.rpa.financial_intelligence_system.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.stereotype.Service;

/**
 * 用户认证信息加载服务：从数据库读取账号、密码、状态及角色/权限列表。
 */
@Service
public class UserPrincipalService implements UserDetailsService {

    private static final Logger log = LoggerFactory.getLogger(UserPrincipalService.class);

    private final JdbcClient jdbc;

    public UserPrincipalService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 按用户名加载用户及其权限集合。
     */
    @Override
    public UserDetails loadUserByUsername(String username) {
        var row = jdbc.sql("SELECT username,password,status FROM sys_user WHERE username=:u")
                .param("u", username).query().singleRow();
        // 角色权限以 ROLE_ 前缀表示，菜单权限直接使用 permission 字段
        var authorities = jdbc.sql("""
                SELECT DISTINCT x.authority FROM (
                  SELECT 'ROLE_'||r.code authority FROM sys_role r
                    JOIN sys_user_role ur ON ur.role_id=r.id
                    JOIN sys_user u ON u.id=ur.user_id
                    WHERE u.username=:u AND r.status
                  UNION
                  SELECT m.permission FROM sys_menu m
                    JOIN sys_role_menu rm ON rm.menu_id=m.id
                    JOIN sys_user_role ur ON ur.role_id=rm.role_id
                    JOIN sys_user u ON u.id=ur.user_id
                    WHERE u.username=:u AND m.permission IS NOT NULL
                ) x""")
                .param("u", username).query(String.class).list().stream()
                .map(SimpleGrantedAuthority::new).toList();
        log.debug("加载用户认证信息 user={} status={} authorities={}",
                username, row.get("status"), authorities.size());
        return User.withUsername(username)
                .password((String) row.get("password"))
                .disabled(!((Boolean) row.get("status")))
                .authorities(authorities)
                .build();
    }

}
