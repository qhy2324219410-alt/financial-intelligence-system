package com.rpa.financial_intelligence_system.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 大模型与向量化服务调用封装（兼容 OpenAI 协议）。
 */
@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);

    private final ObjectMapper mapper;
    private final ModelConfigService configs;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public AiService(ObjectMapper mapper, ModelConfigService configs) {
        this.mapper = mapper;
        this.configs = configs;
    }

    /**
     * 非流式对话：向语言模型发送消息并返回内容、模型名与 token 用量。
     */
    public Map<String, Object> chat(List<Map<String, String>> messages, String model, Double temperature) {
        long start = System.currentTimeMillis();
        var c = configs.active();
        ensure(c.chatApiKey(), "语言模型");
        String selected = blank(model) ? c.chatModel() : model;
        log.info("调用语言模型（非流式）model={} messages={}", selected, messages.size());
        var body = new LinkedHashMap<String, Object>();
        body.put("model", selected);
        body.put("messages", messages);
        body.put("temperature", temperature == null ? c.temperature() : temperature);
        body.put("max_tokens", c.maxTokens());
        JsonNode out = post(c.chatApiUrl(), c.chatApiKey(), body);
        var result = Map.of(
                "content", out.path("choices").path(0).path("message").path("content").asText(),
                "model", out.path("model").asText(c.chatModel()),
                "usage", mapper.convertValue(out.path("usage"), Map.class));
        log.info("语言模型调用完成（非流式）model={} cost={}ms usage={}",
                result.get("model"), System.currentTimeMillis() - start, out.path("usage"));
        return result;
    }

    /**
     * 流式增量回调接口。
     */
    @FunctionalInterface
    public interface StreamListener {
        void onDelta(String content) throws Exception;
    }

    /**
     * 流式对话：逐行解析上游 SSE 响应并回调增量内容。
     */
    public Map<String, Object> chatStream(List<Map<String, String>> messages, String model, Double temperature,
                                          StreamListener listener) {
        long start = System.currentTimeMillis();
        var c = configs.active();
        ensure(c.chatApiKey(), "语言模型");
        String selected = blank(model) ? c.chatModel() : model;
        log.info("调用语言模型（流式）model={} messages={}", selected, messages.size());
        var body = new LinkedHashMap<String, Object>();
        body.put("model", selected);
        body.put("messages", messages);
        body.put("temperature", temperature == null ? c.temperature() : temperature);
        body.put("max_tokens", c.maxTokens());
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));
        try {
            var request = HttpRequest.newBuilder(URI.create(c.chatApiUrl()))
                    .timeout(Duration.ofMinutes(3))
                    .header("Authorization", "Bearer " + c.chatApiKey())
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 != 2) {
                try (var input = response.body()) {
                    String detail = safe(new String(input.readNBytes(1000), StandardCharsets.UTF_8));
                    log.error("上游模型服务流式调用失败 url={} status={} body={}",
                            c.chatApiUrl(), response.statusCode(), detail);
                    throw new IllegalArgumentException("模型服务调用失败（HTTP " + response.statusCode() + "）："
                            + detail);
                }
            }
            String currentModel = selected;
            Map<String, Object> usage = Map.of();
            StringBuilder content = new StringBuilder();
            try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    // 仅处理 SSE 的 data 行
                    if (line.isBlank() || !line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring(5).trim();
                    if (data.equals("[DONE]")) {
                        break;
                    }
                    JsonNode event = mapper.readTree(data);
                    if (event.has("error")) {
                        String message = event.path("error").path("message").asText("模型流式响应失败");
                        log.error("上游模型服务流式响应返回错误事件 model={} message={}", currentModel, message);
                        throw new IllegalArgumentException(message);
                    }
                    if (event.hasNonNull("model")) {
                        currentModel = event.path("model").asText(currentModel);
                    }
                    JsonNode delta = event.path("choices").path(0).path("delta").path("content");
                    if (delta.isTextual() && !delta.asText().isEmpty()) {
                        String chunk = delta.asText();
                        content.append(chunk);
                        listener.onDelta(chunk);
                    }
                    if (event.has("usage") && !event.path("usage").isNull()) {
                        usage = mapper.convertValue(event.path("usage"), Map.class);
                    }
                }
            }
            var result = new LinkedHashMap<String, Object>();
            result.put("content", content.toString());
            result.put("model", currentModel);
            result.put("usage", usage);
            log.info("语言模型调用完成（流式）model={} 内容长度={} cost={}ms usage={}",
                    currentModel, content.length(), System.currentTimeMillis() - start, usage);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("语言模型流式调用被中断 model={}", selected, e);
            throw new IllegalArgumentException("模型调用已中断");
        } catch (Exception e) {
            if (e instanceof IllegalArgumentException illegal) {
                throw illegal;
            }
            log.error("语言模型流式调用异常 model={}: {}", selected, e.getMessage(), e);
            throw new IllegalArgumentException("无法连接模型服务：" + e.getMessage());
        }
    }

    /**
     * 调用向量化接口生成文本 Embedding，并校验返回维度与配置一致。
     */
    public List<Double> embedding(String text) {
        var c = configs.active();
        ensure(c.vectorApiKey(), "向量化服务");
        log.debug("调用向量化模型 model={} 文本长度={}", c.embeddingModel(), text.length());
        JsonNode out = post(c.vectorBaseUrl() + c.vectorApiPath(), c.vectorApiKey(),
                Map.of("model", c.embeddingModel(), "input", text));
        var list = new ArrayList<Double>();
        out.path("data").path(0).path("embedding").forEach(x -> list.add(x.asDouble()));
        if (list.size() != c.embeddingDimensions()) {
            log.error("Embedding 返回维度不一致 model={} 期望={} 实际={}",
                    c.embeddingModel(), c.embeddingDimensions(), list.size());
            throw new IllegalArgumentException("Embedding 实际维度 " + list.size()
                    + " 与配置维度 " + c.embeddingDimensions() + " 不一致");
        }
        log.debug("向量化完成 model={} dimensions={}", c.embeddingModel(), list.size());
        return list;
    }

    /**
     * 测试语言模型连通性并返回耗时。
     */
    public Map<String, Object> testChat() {
        var c = configs.active();
        ensure(c.chatApiKey(), "语言模型");
        long start = System.currentTimeMillis();
        log.info("测试语言模型连通性 url={} model={}", c.chatApiUrl(), c.chatModel());
        JsonNode out = post(c.chatApiUrl(), c.chatApiKey(),
                Map.of("model", c.chatModel(),
                        "messages", List.of(Map.of("role", "user", "content", "只回复 OK")),
                        "max_tokens", 8, "temperature", 0));
        long latency = System.currentTimeMillis() - start;
        log.info("语言模型连通性测试成功 model={} latency={}ms", c.chatModel(), latency);
        return Map.of("success", true, "service", "chat",
                "model", out.path("model").asText(c.chatModel()),
                "latencyMs", latency);
    }

    /**
     * 测试向量化服务连通性并返回维度与耗时。
     */
    public Map<String, Object> testVector() {
        var c = configs.active();
        long start = System.currentTimeMillis();
        log.info("测试向量化服务连通性 url={} model={}", c.vectorBaseUrl() + c.vectorApiPath(), c.embeddingModel());
        var vector = embedding("向量服务连接测试");
        long latency = System.currentTimeMillis() - start;
        log.info("向量化服务连通性测试成功 model={} dimensions={} latency={}ms",
                c.embeddingModel(), vector.size(), latency);
        return Map.of("success", true, "service", "vector", "model", c.embeddingModel(),
                "dimensions", vector.size(), "latencyMs", latency);
    }

    /**
     * 发送 JSON POST 请求并解析响应体。
     */
    private JsonNode post(String url, String key, Object body) {
        long start = System.currentTimeMillis();
        try {
            var req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(90))
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            var res = http.send(req, HttpResponse.BodyHandlers.ofString());
            long cost = System.currentTimeMillis() - start;
            if (res.statusCode() / 100 != 2) {
                String detail = safe(res.body());
                log.error("上游模型服务调用失败 url={} status={} cost={}ms body={}", url, res.statusCode(), cost, detail);
                throw new IllegalArgumentException("模型服务调用失败（HTTP " + res.statusCode() + "）：" + detail);
            }
            log.debug("上游模型服务调用成功 url={} status={} cost={}ms", url, res.statusCode(), cost);
            return mapper.readTree(res.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("模型服务调用被中断 url={}", url, e);
            throw new IllegalArgumentException("模型调用已中断");
        } catch (Exception e) {
            if (e instanceof IllegalArgumentException i) {
                throw i;
            }
            log.error("调用上游模型服务异常 url={} cost={}ms: {}",
                    url, System.currentTimeMillis() - start, e.getMessage(), e);
            throw new IllegalArgumentException("无法连接模型服务：" + e.getMessage());
        }
    }

    /** 校验 API Key 是否已配置。 */
    private void ensure(String key, String name) {
        if (blank(key)) {
            log.warn("{} 尚未配置 API Key，无法发起调用", name);
            throw new IllegalArgumentException(name + "尚未配置 API Key");
        }
    }

    /** 判断字符串是否为空白。 */
    private boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /** 截断上游错误信息，避免响应过长。 */
    private String safe(String s) {
        return s == null ? "未知错误" : s.substring(0, Math.min(500, s.length()));
    }

}
