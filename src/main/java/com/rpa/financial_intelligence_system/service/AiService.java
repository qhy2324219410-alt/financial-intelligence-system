// [AI-MIG v1.0.1 | 2026-12-27] 统一的 FastAPI 客户端。Java 转发业务请求，Python 负责选择模型、推理及持久化。
package com.rpa.financial_intelligence_system.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import java.net.http.HttpClient;

/** Only the gateway supplies the authenticated identity. No provider keys cross this boundary. */
@Service
public class AiService {
    private final WebClient client;
    private static final Duration TIMEOUT = Duration.ofSeconds(165);

    // 复用 WebClient。内部密钥由配置注入，不能从浏览器请求头复制，也不能写入日志。
    public AiService(@Value("${finance.ai.url:http://127.0.0.1:8012}") String base,
                     @Value("${finance.ai.token}") String token) {
        if (token.isBlank()) throw new IllegalStateException("缺少 FastAPI 服务密钥");
        client = WebClient.builder().baseUrl(base)
                // 显式使用 HTTP/1.1 与本地 Uvicorn 通信，避免明文 HTTP/2 升级请求。
                .clientConnector(new JdkClientHttpConnector(HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(8)).build()))
                .defaultHeader("X-Finance-Token", token)
                // 限制单次响应解码所需的缓冲区，兼顾较长的历史记录和文档内容。
                .codecs(c -> c.defaultCodecs().maxInMemorySize(32 * 1024 * 1024)).build();
    }

    // action 来自 Java 内部固定映射。username、ip、data 与 Python 的 Request 字段保持一致。
    private WebClient.ResponseSpec post(String action, Object body, String user, String ip) {
        return client.post().uri("/internal/finance/" + action)
                .headers(h -> {
                    // 透传同一请求 ID，便于从 Spring 日志定位到 FastAPI 调用。
                    String id = MDC.get("requestId");
                    if (id != null) h.set("X-Request-Id", id);
                })
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("username", user, "ip", ip, "data", body))
                // 在解码正常响应之前处理上游 HTTP 错误，优先使用 FastAPI 的统一 message 字段。
                .retrieve().onStatus(s -> s.isError(), r -> r.bodyToMono(JsonNode.class)
                        .map(e -> new IllegalArgumentException(e.path("message").asText("AI 服务请求失败"))));
    }

    // 普通 MVC 请求同步等待单个 JSON 结果。此方法会阻塞调用线程，不应在 Reactor 事件循环内调用。
    public JsonNode call(String action, Object body, String user, String ip) {
        return post(action, body, user, ip).bodyToMono(JsonNode.class)
                .onErrorMap(e -> !(e instanceof IllegalArgumentException),
                        e -> new IllegalArgumentException("FastAPI 服务不可用", e))
                .block(TIMEOUT);
    }

    // 由 ragTaskExecutor 执行。只发送页码和文本，大文档索引另设一小时等待上限。
    public JsonNode index(long documentId, List<KnowledgeParserService.ParsedPage> pages) {
        return post("index", Map.of("documentId", documentId, "pages", pages), "", "")
                .bodyToMono(JsonNode.class).block(Duration.ofMinutes(60));
    }

    // 逐事件转发 Python 的事件名和 JSON 字符串。timeout 约束首帧和帧间等待时间。
    public Flux<ServerSentEvent<String>> stream(Object body, String user, String ip) {
        return post("stream", body, user, ip)
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .timeout(TIMEOUT)
                // 连接或解码失败时发送前端可识别的 error 事件，避免把异常详情直接展示给用户。
                .onErrorResume(e -> Flux.just(ServerSentEvent.builder(
                        "{\"message\":\"AI 服务连接异常，请检查 FastAPI 或会话权限\"}").event("error").build()));
    }
}
