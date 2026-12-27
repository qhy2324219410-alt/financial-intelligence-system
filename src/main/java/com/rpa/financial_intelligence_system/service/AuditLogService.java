// [AI-MIG v1.0.1 | 2026-12-27] Java 保留登录和操作日志。AI 请求、回答及 Token 由 app/finance/chat.py 的 finish 统一写入 ai_chat_log。
package com.rpa.financial_intelligence_system.service;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;


/**
 * 审计日志服务：写入登录日志和操作日志。
 */
@Service
public class AuditLogService {


    private final JdbcClient jdbc;

    public AuditLogService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 记录登录日志。
     */
    public void login(String username, String ip, String agent, boolean status, String message) {
        jdbc.sql("INSERT INTO sys_login_log(username,ip_address,user_agent,status,message) "
                        + "VALUES(:u,:ip,:a,:s,:m)")
                .param("u", clip(username, 80))
                .param("ip", clip(ip, 64))
                .param("a", clip(agent, 500))
                .param("s", status)
                .param("m", clip(message, 300))
                .update();
    }

    /**
     * 记录接口操作日志，成功与否以 HTTP 状态码是否小于 400 判定。
     */
    public void operation(String username, String module, String operation, String method, String uri,
                          String ip, int status, long duration, String error) {
        jdbc.sql("INSERT INTO sys_operation_log(username,module,operation,method,request_uri,ip_address,"
                        + "status_code,success,duration_ms,error_message) VALUES(:u,:mo,:o,:me,:r,:ip,:sc,:s,:d,:e)")
                .param("u", clip(username, 80))
                .param("mo", clip(module, 80))
                .param("o", operation)
                .param("me", method)
                .param("r", clip(uri, 500))
                .param("ip", clip(ip, 64))
                .param("sc", status)
                .param("s", status < 400)
                .param("d", duration)
                .param("e", clip(error, 1000))
                .update();
    }

    /** 截断超长字段以匹配数据库列长度。 */
    private String clip(String s, int n) {
        return s == null ? null : s.substring(0, Math.min(n, s.length()));
    }

}
