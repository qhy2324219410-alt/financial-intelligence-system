package com.rpa.financial_intelligence_system.common;

import com.rpa.financial_intelligence_system.security.RequestLogFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;
import java.util.stream.Collectors;

/**
 * 全局异常处理器，统一将异常转换为前端可解析的响应格式，并记录完整的服务端错误日志。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 处理请求参数校验异常，返回字段级错误信息。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<?> validation(MethodArgumentNotValidException e, HttpServletRequest request) {
        Map<String, String> errors = e.getBindingResult().getFieldErrors().stream()
                .collect(Collectors.toMap(f -> f.getField(), f -> f.getDefaultMessage(), (a, b) -> a));
        log.warn("参数校验失败 {} user={} errors={}", location(request), user(), errors);
        return failure(HttpStatus.BAD_REQUEST, "参数校验失败", request, errors);
    }

    /**
     * 处理 Spring 6.1+ 方法参数校验异常（如 @RequestParam 上的 @Min/@Max）。
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<?> methodValidation(HandlerMethodValidationException e, HttpServletRequest request) {
        log.warn("接口参数校验失败 {} user={}: {}", location(request), user(), e.getMessage());
        return failure(HttpStatus.BAD_REQUEST, "参数校验失败", request, null);
    }

    /**
     * 处理请求体 JSON 解析失败。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> notReadable(HttpMessageNotReadableException e, HttpServletRequest request) {
        String reason = e.getMostSpecificCause() == null ? e.getMessage() : e.getMostSpecificCause().getMessage();
        log.warn("请求体解析失败 {} user={}: {}", location(request), user(), reason);
        return failure(HttpStatus.BAD_REQUEST, "请求体格式错误", request, null);
    }

    /**
     * 处理缺少必填请求参数。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<?> missingParam(MissingServletRequestParameterException e, HttpServletRequest request) {
        log.warn("缺少请求参数 {} user={} param={}", location(request), user(), e.getParameterName());
        return failure(HttpStatus.BAD_REQUEST, "缺少请求参数：" + e.getParameterName(), request, null);
    }

    /**
     * 处理请求参数类型不匹配。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<?> typeMismatch(MethodArgumentTypeMismatchException e, HttpServletRequest request) {
        log.warn("请求参数类型错误 {} user={} param={} value={}",
                location(request), user(), e.getName(), e.getValue());
        return failure(HttpStatus.BAD_REQUEST, "请求参数类型错误：" + e.getName(), request, null);
    }

    /**
     * 处理请求方法不支持。
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<?> methodNotSupported(HttpRequestMethodNotSupportedException e, HttpServletRequest request) {
        log.warn("请求方法不支持 {} user={} method={}", location(request), user(), e.getMethod());
        return failure(HttpStatus.METHOD_NOT_ALLOWED, "不支持的请求方法：" + e.getMethod(), request, null);
    }

    /**
     * 处理接口路径不存在。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<?> notFound(NoResourceFoundException e, HttpServletRequest request) {
        log.warn("请求资源不存在 {} user={}", location(request), user());
        return failure(HttpStatus.NOT_FOUND, "接口不存在", request, null);
    }

    /**
     * 处理权限不足异常。
     */
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<?> denied(AccessDeniedException e, HttpServletRequest request) {
        log.warn("无权执行此操作 {} user={}", location(request), user());
        return failure(HttpStatus.FORBIDDEN, "无权执行此操作", request, null);
    }

    /**
     * 处理业务参数非法异常（属于可预期的业务错误，不打印堆栈）。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> bad(IllegalArgumentException e, HttpServletRequest request) {
        log.warn("业务处理失败 {} user={}: {}", location(request), user(), e.getMessage());
        return failure(HttpStatus.BAD_REQUEST, e.getMessage(), request, null);
    }

    /**
     * 处理数据库访问异常，记录完整堆栈并返回通用错误提示。
     */
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<?> database(DataAccessException e, HttpServletRequest request) {
        log.error("数据库操作失败 {} user={}: {}", location(request), user(), e.getMostSpecificCause().getMessage(), e);
        return failure(HttpStatus.INTERNAL_SERVER_ERROR, "数据库操作失败，请联系管理员", request, null);
    }

    /**
     * 兜底处理未预期的运行时异常，记录完整堆栈便于排查。
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<?> error(Exception e, HttpServletRequest request) {
        log.error("系统未预期异常 {} user={}: {}", location(request), user(), e.getMessage(), e);
        return failure(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), request, null);
    }

    /** 拼接请求方法与路径，便于在日志中定位接口（不记录 query 参数以免泄露敏感信息）。 */
    private String location(HttpServletRequest request) {
        if (request == null) {
            return "-";
        }
        return request.getMethod() + " " + request.getRequestURI();
    }

    /** 获取当前登录用户名（认证过滤器校验成功后写入 MDC/SecurityContext）。 */
    private String user() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName())) {
            return auth.getName();
        }
        String mdcUser = MDC.get(RequestLogFilter.USER);
        return mdcUser == null ? "anonymous" : mdcUser;
    }

    /** SSE 响应已经锁定为 text/event-stream 时，必须返回合法 SSE 帧，不能再写普通 JSON。 */
    private ResponseEntity<?> failure(HttpStatus status, String message, HttpServletRequest request, Object data) {
        String safe = message == null || message.isBlank() ? "服务器处理失败" : message;
        if (isSse(request)) {
            // 对错误信息做 JSON 字符串转义，保证 SSE 帧格式合法
            String escaped = safe.replace("\\", "\\\\").replace("\"", "\\\"")
                    .replace("\r", " ").replace("\n", " ");
            return ResponseEntity.status(status).contentType(MediaType.TEXT_EVENT_STREAM)
                    .body("event: error\ndata: {\"message\":\"" + escaped + "\"}\n\n");
        }
        return ResponseEntity.status(status).body(new ApiResponse<>(status.value(), safe, data));
    }

    /**
     * 判断当前请求是否为 SSE 流式请求。
     */
    private boolean isSse(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String uri = request.getRequestURI();
        String accept = request.getHeader("Accept");
        return (uri != null && uri.endsWith("/api/ai/chat/stream"))
                || (accept != null && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE));
    }

}
