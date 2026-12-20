package com.rpa.financial_intelligence_system.controller;

import com.rpa.financial_intelligence_system.common.ApiResponse;
import com.rpa.financial_intelligence_system.service.AiService;
import com.rpa.financial_intelligence_system.service.AuditLogService;
import com.rpa.financial_intelligence_system.service.KnowledgeRetrievalService;
import com.rpa.financial_intelligence_system.service.ModelConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * AI 智能中心控制器：模型对话（普通与 SSE 流式）、会话历史、知识库条目及模型设置。
 */
@Tag(name = "AI 智能中心")
@RestController
@RequestMapping("/api/ai")
public class AiController {

    private static final Logger log = LoggerFactory.getLogger(AiController.class);

    /** 默认只把最相关的少量父块交给模型，避免上下文膨胀和来源卡片过多。 */
    private static final int RAG_TOP_K = 4;

    private final AiService ai;
    private final JdbcClient jdbc;
    private final ModelConfigService configs;
    private final AuditLogService logs;
    private final KnowledgeRetrievalService retrieval;

    public AiController(AiService ai, JdbcClient jdbc, ModelConfigService configs, AuditLogService logs,
                        KnowledgeRetrievalService retrieval) {
        this.ai = ai;
        this.jdbc = jdbc;
        this.configs = configs;
        this.logs = logs;
        this.retrieval = retrieval;
    }

    /**
     * 对话请求体。
     */
    record ChatReq(@NotEmpty List<Map<String, String>> messages, String model, Double temperature,
                   Long conversationId, List<Long> knowledgeBaseIds) {
    }

    /**
     * 会话标题请求体。
     */
    record ConversationReq(@Size(max = 160) String title) {
    }

    /**
     * 简易知识条目请求体。
     */
    record KnowledgeReq(@NotBlank String title, @NotBlank String content) {
    }

    /**
     * 模型服务配置表单。
     */
    record ConfigReq(@NotBlank String name, @NotBlank String provider, @NotBlank String chatApiUrl,
                     String chatApiKey, @NotBlank String chatModel,
                     @DecimalMin("0") @DecimalMax("2") Double temperature,
                     @Min(1) Integer maxTokens, @NotBlank String vectorBaseUrl, @NotBlank String vectorApiPath,
                     String vectorApiKey, @NotBlank String embeddingModel,
                     @Min(1024) @Max(1024) Integer embeddingDimensions,
                     @Min(1) @Max(16) Integer vectorConcurrency, Boolean enabled) {
    }

    /**
     * 非流式模型对话：按需检索知识库并注入上下文，记录对话日志。
     */
    @Operation(summary = "模型对话")
    @PostMapping("/chat")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> chat(@Valid @RequestBody ChatReq q, Authentication auth, HttpServletRequest req) {
        long start = System.currentTimeMillis();
        log.info("AI 对话请求 user={} model={} messages={} knowledgeBases={}",
                auth.getName(), q.model(), q.messages().size(), q.knowledgeBaseIds());
        try {
            var hits = retrieve(q, uid(auth));
            var messages = withContext(q.messages(), hits);
            var out = new LinkedHashMap<>(ai.chat(messages, q.model(), q.temperature()));
            if (!hits.isEmpty()) {
                out.put("sources", sourceCards(hits));
            }
            long cost = System.currentTimeMillis() - start;
            logs.chat(auth.getName(), String.valueOf(out.get("model")), messages, out,
                    cost, "SUCCESS", null, req.getRemoteAddr());
            log.info("AI 对话完成 user={} model={} sources={} cost={}ms usage={}",
                    auth.getName(), out.get("model"), hits.size(), cost, out.get("usage"));
            return ApiResponse.ok(out);
        } catch (RuntimeException e) {
            long cost = System.currentTimeMillis() - start;
            logs.chat(auth.getName(), q.model(), q.messages(), null, cost,
                    "FAILED", e.getMessage(), req.getRemoteAddr());
            log.warn("AI 对话失败 user={} model={} cost={}ms: {}",
                    auth.getName(), q.model(), cost, e.getMessage());
            throw e;
        }
    }

    /**
     * SSE 流式模型对话：在虚拟线程中调用模型并逐段推送 delta，同时持久化会话消息。
     */
    @Operation(summary = "流式模型对话（SSE），可选挂载知识库")
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("hasAuthority('ai:chat')")
    SseEmitter chatStream(@Valid @RequestBody ChatReq q, Authentication auth, HttpServletRequest req) {
        var emitter = new SseEmitter(180_000L);
        String username = auth.getName();
        String ip = req.getRemoteAddr();
        long start = System.currentTimeMillis();
        long userId = uid(auth);
        long conversationId = q.conversationId() == null
                ? createConversation(userId, "新会话")
                : ownedConversation(q.conversationId(), userId);
        String userContent = lastUserContent(q.messages());
        log.info("AI 流式对话开始 user={} model={} conversationId={} messages={} knowledgeBases={}",
                username, q.model(), conversationId, q.messages().size(), q.knowledgeBaseIds());
        // 虚拟线程不会自动继承 MDC，手动复制请求链路信息
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        emitter.onTimeout(() -> log.warn("AI 流式对话超时 user={} conversationId={}", username, conversationId));
        emitter.onError(ex -> log.warn("AI 流式对话连接异常 user={} conversationId={}: {}",
                username, conversationId, ex.getMessage()));
        Thread.ofVirtual().name("ai-stream-" + username).start(() -> {
            if (mdc != null) {
                MDC.setContextMap(mdc);
            }
            StringBuilder partial = new StringBuilder();
            try {
                storeMessage(conversationId, "user", userContent, null, null, "SUCCESS", null);
                updateConversationTitle(conversationId, userContent);
                var hits = retrieve(q, userId);
                var messages = withContext(q.messages(), hits);
                emitter.send(SseEmitter.event().name("conversation").data(Map.of("id", conversationId)));
                if (!hits.isEmpty()) {
                    emitter.send(SseEmitter.event().name("sources").data(sourceCards(hits)));
                }
                var out = ai.chatStream(messages, q.model(), q.temperature(), chunk -> {
                    partial.append(chunk);
                    emitter.send(SseEmitter.event().name("delta").data(Map.of("content", chunk)));
                });
                if (!hits.isEmpty()) {
                    out.put("sources", sourceCards(hits));
                }
                long cost = System.currentTimeMillis() - start;
                logs.chat(username, String.valueOf(out.get("model")), messages, out,
                        cost, "SUCCESS", null, ip);
                storeMessage(conversationId, "assistant", String.valueOf(out.get("content")),
                        String.valueOf(out.get("model")), usage(out), "SUCCESS", null);
                jdbc.sql("UPDATE ai_conversation SET model=:m,updated_at=now() WHERE id=:id")
                        .param("m", out.get("model")).param("id", conversationId).update();
                emitter.send(SseEmitter.event().name("done").data(Map.of("conversationId", conversationId,
                        "model", out.get("model"), "usage", out.get("usage"))));
                emitter.complete();
                log.info("AI 流式对话完成 user={} conversationId={} model={} 内容长度={} cost={}ms usage={}",
                        username, conversationId, out.get("model"), partial.length(), cost, out.get("usage"));
            } catch (Exception e) {
                long cost = System.currentTimeMillis() - start;
                log.error("AI 流式对话失败 user={} conversationId={} model={} cost={}ms: {}",
                        username, conversationId, q.model(), cost, e.getMessage(), e);
                try {
                    logs.chat(username, q.model(), q.messages(), null, cost, "FAILED", e.getMessage(), ip);
                    storeMessage(conversationId, "assistant", partial.toString(), q.model(), null,
                            "FAILED", e.getMessage());
                    emitter.send(SseEmitter.event().name("error").data(Map.of("message",
                            Optional.ofNullable(e.getMessage()).orElse("模型流式响应失败"))));
                    emitter.complete();
                } catch (Exception sendError) {
                    log.warn("发送 AI 流式错误事件失败 user={} conversationId={}: {}",
                            username, conversationId, sendError.getMessage());
                    emitter.completeWithError(e);
                }
            } finally {
                MDC.clear();
            }
        });
        return emitter;
    }

    /**
     * 查询当前用户的模型会话列表，支持按标题或最后一条消息关键字过滤。
     */
    @Operation(summary = "查询我的模型会话记录")
    @GetMapping("/conversations")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> conversations(Authentication auth, @RequestParam(defaultValue = "") String keyword) {
        long userId = uid(auth);
        return ApiResponse.ok(jdbc.sql("""
                SELECT c.id,c.title,c.model,c.created_at,c.updated_at,COALESCE(x.message_count,0) message_count,x.last_content
                FROM ai_conversation c LEFT JOIN LATERAL(
                  SELECT count(*) message_count,(array_agg(m.content ORDER BY m.id DESC))[1] last_content
                  FROM ai_conversation_message m WHERE m.conversation_id=c.id
                ) x ON true WHERE c.user_id=:u AND (:k='' OR c.title ILIKE '%'||:k||'%' OR COALESCE(x.last_content,'') ILIKE '%'||:k||'%')
                ORDER BY c.updated_at DESC LIMIT 100
                """).param("u", userId).param("k", keyword.trim()).query().listOfRows());
    }

    /**
     * 新建模型会话。
     */
    @Operation(summary = "新建模型会话")
    @PostMapping("/conversations")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> createConversation(@RequestBody(required = false) ConversationReq q, Authentication auth) {
        String title = q == null || q.title() == null || q.title().isBlank() ? "新会话" : q.title().trim();
        long id = createConversation(uid(auth), title);
        log.info("新建 AI 会话 user={} conversationId={} title={}", auth.getName(), id, title);
        return ApiResponse.ok(Map.of("id", id, "title", title));
    }

    /**
     * 查询指定会话的消息记录（校验会话归属）。
     */
    @Operation(summary = "查询模型会话消息")
    @GetMapping("/conversations/{id}/messages")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> conversationMessages(@PathVariable long id, Authentication auth) {
        ownedConversation(id, uid(auth));
        return ApiResponse.ok(jdbc.sql("SELECT id,role,content,model,prompt_tokens,completion_tokens,"
                        + "total_tokens,status,error_message,created_at FROM ai_conversation_message "
                        + "WHERE conversation_id=:id ORDER BY id")
                .param("id", id).query().listOfRows());
    }

    /**
     * 重命名模型会话。
     */
    @Operation(summary = "重命名模型会话")
    @PutMapping("/conversations/{id}")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> renameConversation(@PathVariable long id, @Valid @RequestBody ConversationReq q,
                                      Authentication auth) {
        ownedConversation(id, uid(auth));
        if (q.title() == null || q.title().isBlank()) {
            throw new IllegalArgumentException("会话标题不能为空");
        }
        jdbc.sql("UPDATE ai_conversation SET title=:t,updated_at=now() WHERE id=:id")
                .param("t", q.title().trim()).param("id", id).update();
        log.info("重命名 AI 会话 user={} conversationId={} title={}", auth.getName(), id, q.title().trim());
        return ApiResponse.ok();
    }

    /**
     * 删除模型会话及其消息（级联删除）。
     */
    @Operation(summary = "删除模型会话及消息")
    @DeleteMapping("/conversations/{id}")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> deleteConversation(@PathVariable long id, Authentication auth) {
        ownedConversation(id, uid(auth));
        jdbc.sql("DELETE FROM ai_conversation WHERE id=:id").param("id", id).update();
        log.info("删除 AI 会话 user={} conversationId={}", auth.getName(), id);
        return ApiResponse.ok();
    }

    /**
     * 查询简易知识条目列表。
     */
    @GetMapping("/knowledge")
    @PreAuthorize("hasAuthority('ai:knowledge:list')")
    ApiResponse<?> list() {
        return ApiResponse.ok(jdbc.sql("SELECT id,title,content,created_at,updated_at FROM ai_knowledge ORDER BY id DESC")
                .query().listOfRows());
    }

    /**
     * 新增知识条目并同步生成向量。
     */
    @PostMapping("/knowledge")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> add(@Valid @RequestBody KnowledgeReq q, Authentication auth) {
        var v = toVector(ai.embedding(q.content()));
        long userId = uid(auth);
        long id = jdbc.sql("INSERT INTO ai_knowledge(title,content,embedding,created_by) "
                        + "VALUES(:t,:c,cast(:e as vector),:u) RETURNING id")
                .param("t", q.title()).param("c", q.content()).param("e", v).param("u", userId)
                .query(Long.class).single();
        log.info("新增 AI 知识条目 user={} id={} title={}", auth.getName(), id, q.title());
        return ApiResponse.ok(Map.of("id", id));
    }

    /**
     * 修改知识条目并重新生成向量。
     */
    @PutMapping("/knowledge/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> edit(@PathVariable long id, @Valid @RequestBody KnowledgeReq q) {
        jdbc.sql("UPDATE ai_knowledge SET title=:t,content=:c,embedding=cast(:e as vector),updated_at=now() "
                        + "WHERE id=:id")
                .param("t", q.title()).param("c", q.content())
                .param("e", toVector(ai.embedding(q.content()))).param("id", id).update();
        log.info("修改 AI 知识条目 id={} title={}", id, q.title());
        return ApiResponse.ok();
    }

    /**
     * 删除知识条目。
     */
    @DeleteMapping("/knowledge/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> del(@PathVariable long id) {
        jdbc.sql("DELETE FROM ai_knowledge WHERE id=:id").param("id", id).update();
        log.info("删除 AI 知识条目 id={}", id);
        return ApiResponse.ok();
    }

    /**
     * 按向量相似度检索知识条目。
     */
    @GetMapping("/knowledge/search")
    ApiResponse<?> search(@RequestParam String q, @RequestParam(defaultValue = "5") int limit) {
        var rows = jdbc.sql("SELECT id,title,content,1-(embedding <=> cast(:e as vector)) similarity "
                        + "FROM ai_knowledge WHERE embedding IS NOT NULL ORDER BY embedding <=> cast(:e as vector) "
                        + "LIMIT :n")
                .param("e", toVector(ai.embedding(q)))
                .param("n", Math.min(Math.max(limit, 1), 20)).query().listOfRows();
        log.info("AI 知识条目检索 keywordLength={} limit={} 返回={}", q.length(), limit, rows.size());
        return ApiResponse.ok(rows);
    }

    /**
     * 查询模型服务配置列表（密钥脱敏）。
     */
    @GetMapping("/settings")
    @PreAuthorize("hasAuthority('ai:settings')")
    ApiResponse<?> settings() {
        return ApiResponse.ok(configs.list());
    }

    /**
     * 新增模型服务配置。
     */
    @PostMapping("/settings")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> addConfig(@Valid @RequestBody ConfigReq q) {
        long id = configs.save(null, q.name(), q.provider(), q.chatApiUrl(),
                q.chatApiKey(), q.chatModel(), q.temperature(), q.maxTokens(), q.vectorBaseUrl(),
                q.vectorApiPath(), q.vectorApiKey(), q.embeddingModel(), q.embeddingDimensions(),
                q.vectorConcurrency(), q.enabled());
        log.info("新增模型配置 id={} name={} provider={} chatModel={} chatApiUrl={} enabled={}",
                id, q.name(), q.provider(), q.chatModel(), q.chatApiUrl(), q.enabled());
        return ApiResponse.ok(Map.of("id", id));
    }

    /**
     * 编辑模型服务配置。
     */
    @PutMapping("/settings/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> editConfig(@PathVariable long id, @Valid @RequestBody ConfigReq q) {
        configs.save(id, q.name(), q.provider(), q.chatApiUrl(), q.chatApiKey(), q.chatModel(),
                q.temperature(), q.maxTokens(), q.vectorBaseUrl(), q.vectorApiPath(), q.vectorApiKey(),
                q.embeddingModel(), q.embeddingDimensions(), q.vectorConcurrency(), q.enabled());
        log.info("修改模型配置 id={} name={} provider={} chatModel={} chatApiUrl={} enabled={}",
                id, q.name(), q.provider(), q.chatModel(), q.chatApiUrl(), q.enabled());
        return ApiResponse.ok();
    }

    /**
     * 删除模型服务配置（启用中的配置不可删除）。
     */
    @DeleteMapping("/settings/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> delConfig(@PathVariable long id) {
        configs.delete(id);
        log.info("删除模型配置 id={}", id);
        return ApiResponse.ok();
    }

    /**
     * 测试语言模型服务连通性。
     */
    @PostMapping("/settings/test/chat")
    @PreAuthorize("hasAuthority('ai:settings')")
    ApiResponse<?> testChat() {
        return ApiResponse.ok(ai.testChat());
    }

    /**
     * 测试向量化服务连通性。
     */
    @PostMapping("/settings/test/vector")
    @PreAuthorize("hasAuthority('ai:settings')")
    ApiResponse<?> testVector() {
        return ApiResponse.ok(ai.testVector());
    }

    /**
     * 根据请求指定的知识库与用户问题执行混合检索。
     */
    private List<Map<String, Object>> retrieve(ChatReq q, long userId) {
        return retrieval.search(q.knowledgeBaseIds() == null ? List.of() : q.knowledgeBaseIds(),
                userId, lastUserContent(q.messages()), RAG_TOP_K);
    }

    /**
     * 将检索到的参考文档拼装为 system 上下文消息，置于对话消息最前。
     */
    private List<Map<String, String>> withContext(List<Map<String, String>> messages,
                                                  List<Map<String, Object>> hits) {
        if (hits.isEmpty()) {
            return messages;
        }
        var result = new ArrayList<Map<String, String>>();
        result.add(Map.of("role", "system", "content", contextPrompt(hits)));
        result.addAll(messages);
        return result;
    }

    /**
     * 生成带引用编号的 RAG 系统提示词。
     */
    private String contextPrompt(List<Map<String, Object>> hits) {
        var context = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            var hit = hits.get(i);
            Object page = hit.get("pageNumber");
            context.append("[").append(i + 1).append("] [文档: ").append(hit.get("documentName"));
            if (page != null) {
                context.append("，第 ").append(page).append(" 页");
            }
            context.append("]\n").append(hit.get("content")).append("\n\n");
        }
        return "你是一个严谨的企业知识库助手。请严格根据以下给出的【参考文档】回答用户的【问题】。\n"
                + "【参考文档】:\n" + context
                + "【回答准则】:\n"
                + "1. 仅基于上述【参考文档】提供的内容回答，禁止引入外部常识或进行未经根据的推测。\n"
                + "2. 若参考文档中无相关信息，请明确回答“根据当前知识库，无法回答该问题。”\n"
                + "3. 请在引用信息的句子末尾标注引用编号（如 [1]、[2]），不要重复输出完整文件名。";
    }

    /**
     * 将检索命中结果转换为前端展示的来源卡片。
     */
    private List<Map<String, Object>> sourceCards(List<Map<String, Object>> hits) {
        return hits.stream().<Map<String, Object>>map(hit -> {
            var card = new LinkedHashMap<String, Object>();
            card.put("sourceIndex", hits.indexOf(hit) + 1);
            card.put("chunkId", hit.get("chunkId"));
            card.put("documentId", hit.get("documentId"));
            card.put("documentName", hit.get("documentName"));
            card.put("knowledgeBaseId", hit.get("knowledgeBaseId"));
            card.put("knowledgeBaseName", hit.get("knowledgeBaseName"));
            card.put("pageNumber", hit.get("pageNumber"));
            card.put("content", hit.get("content"));
            card.put("score", hit.get("fusedScore"));
            return card;
        }).toList();
    }

    /**
     * 根据当前登录用户名获取用户 ID。
     */
    private long uid(Authentication auth) {
        return jdbc.sql("SELECT id FROM sys_user WHERE username=:u").param("u", auth.getName())
                .query(Long.class).single();
    }

    /**
     * 创建新会话并返回会话 ID。
     */
    private long createConversation(long userId, String title) {
        return jdbc.sql("INSERT INTO ai_conversation(user_id,title) VALUES(:u,:t) RETURNING id")
                .param("u", userId).param("t", title).query(Long.class).single();
    }

    /**
     * 校验会话存在且归属指定用户，返回会话 ID。
     */
    private long ownedConversation(long id, long userId) {
        return jdbc.sql("SELECT id FROM ai_conversation WHERE id=:id AND user_id=:u")
                .param("id", id).param("u", userId).query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或无权访问"));
    }

    /**
     * 提取消息列表中最后一条用户消息的文本内容。
     */
    private String lastUserContent(List<Map<String, String>> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i);
            if ("user".equals(message.get("role"))) {
                return Optional.ofNullable(message.get("content")).orElse("");
            }
        }
        throw new IllegalArgumentException("缺少用户消息");
    }

    /**
     * 首次对话时用用户问题前 36 个字符自动生成会话标题。
     */
    private void updateConversationTitle(long id, String content) {
        String title = content.replaceAll("\\s+", " ").trim();
        if (title.length() > 36) {
            title = title.substring(0, 36) + "…";
        }
        jdbc.sql("UPDATE ai_conversation SET title=CASE WHEN title='新会话' THEN :t ELSE title END,"
                        + "updated_at=now() WHERE id=:id")
                .param("t", title.isBlank() ? "新会话" : title).param("id", id).update();
    }

    /**
     * 提取模型响应中的 token 用量信息。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> usage(Map<String, Object> out) {
        return out.get("usage") instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /**
     * 持久化单条会话消息及 token 用量、状态信息。
     */
    private void storeMessage(long conversationId, String role, String content, String model,
                              Map<String, Object> usage, String status, String error) {
        Map<String, Object> u = usage == null ? Map.of() : usage;
        jdbc.sql("INSERT INTO ai_conversation_message(conversation_id,role,content,model,prompt_tokens,"
                        + "completion_tokens,total_tokens,status,error_message) "
                        + "VALUES(:c,:r,:x,:m,:p,:o,:t,:s,:e)")
                .param("c", conversationId).param("r", role)
                .param("x", Optional.ofNullable(content).orElse("")).param("m", model)
                .param("p", number(u.get("prompt_tokens")))
                .param("o", number(u.get("completion_tokens")))
                .param("t", number(u.get("total_tokens")))
                .param("s", status)
                .param("e", error == null ? null : error.substring(0, Math.min(1000, error.length())))
                .update();
    }

    /**
     * 将数值对象安全转换为 Integer，非数字返回 null。
     */
    private Integer number(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    /**
     * 将向量转换为 pgvector 可解析的数组字面量。
     */
    private String toVector(List<Double> v) {
        return v.toString();
    }

}
