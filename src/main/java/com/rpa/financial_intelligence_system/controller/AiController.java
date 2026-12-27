// [AI-MIG v1.0.1 | 2026-12-27] 保留原 /api/ai 契约和 Spring Security 方法权限。内部操作名对应 Python router.dispatch。
package com.rpa.financial_intelligence_system.controller;

import com.rpa.financial_intelligence_system.common.ApiResponse;
import com.rpa.financial_intelligence_system.service.AiService;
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
import org.springframework.http.MediaType;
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
import reactor.core.publisher.Flux;
import org.springframework.http.codec.ServerSentEvent;

import java.util.List;
import java.util.Map;

/**
 * AI 智能中心控制器：模型对话（普通与 SSE 流式）、会话历史、知识库条目及模型设置。
 */
@Tag(name = "AI 智能中心")
@RestController
@RequestMapping("/api/ai")
public class AiController {

    private final AiService ai;

    public AiController(AiService ai) {
        this.ai = ai;
    }

    // messages 由页面按轮次传入。conversationId 标识会话，knowledgeBaseIds 非空时启用检索。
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

    // 普通调用等待 Python 返回完整回答，沿用 ApiResponse 包装。身份和 IP 来自服务端上下文。
    @PostMapping("/chat")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> chat(@Valid @RequestBody ChatReq q, Authentication auth, HttpServletRequest req) {
        return ApiResponse.ok(ai.call("chat", q, auth.getName(), req.getRemoteAddr()));
    }

    // SSE 直接向 MVC 返回事件流。避免额外包装 JSON 或聚合 Flux，否则前端不能逐段渲染。
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("hasAuthority('ai:chat')")
    Flux<ServerSentEvent<String>> chatStream(@Valid @RequestBody ChatReq q, Authentication auth, HttpServletRequest req) {
        return ai.stream(q, auth.getName(), req.getRemoteAddr());
    }

    // 会话查询及下方各项操作都传入当前登录名，由 Python 校验会话归属。
    @GetMapping("/conversations")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> conversations(Authentication auth, @RequestParam(defaultValue = "") String keyword) {
        return ApiResponse.ok(ai.call("conversations", Map.of("keyword", keyword), auth.getName(), ""));
    }

    // 兼容无请求体的新建操作，Python 负责生成默认标题。
    @PostMapping("/conversations")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> createConversation(@RequestBody(required = false) ConversationReq q, Authentication auth) {
        return ApiResponse.ok(ai.call("create", q == null ? Map.of() : q, auth.getName(), ""));
    }

    // 只转发路径中的会话 ID，消息按入库顺序返回并带上用量、状态等历史字段。
    @GetMapping("/conversations/{id}/messages")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> conversationMessages(@PathVariable long id, Authentication auth) {
        return ApiResponse.ok(ai.call("messages", Map.of("id", id), auth.getName(), ""));
    }

    // Map.of 不接受 null，空标题交由仓储层按业务规则拒绝。
    @PutMapping("/conversations/{id}")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> renameConversation(@PathVariable long id, @Valid @RequestBody ConversationReq q,
                                      Authentication auth) {
        return ApiResponse.ok(ai.call("rename", Map.of("id", id, "title", q.title() == null ? "" : q.title()), auth.getName(), ""));
    }

    // Python 校验所有者后删除会话，关联消息由数据库外键级联清理。
    @DeleteMapping("/conversations/{id}")
    @PreAuthorize("hasAuthority('ai:chat')")
    ApiResponse<?> deleteConversation(@PathVariable long id, Authentication auth) {
        return ApiResponse.ok(ai.call("delete", Map.of("id", id), auth.getName(), ""));
    }

    // 以下接口操作独立知识条目。文档上传和重建索引由 KnowledgeDocumentService 调度。
    @GetMapping("/knowledge")
    @PreAuthorize("hasAuthority('ai:knowledge:list')")
    ApiResponse<?> list() {
        return ApiResponse.ok(ai.call("knowledge", Map.of(), "", ""));
    }

    // 写入时以当前用户为创建人，由 FastAPI 生成正文向量。
    @PostMapping("/knowledge")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> add(@Valid @RequestBody KnowledgeReq q, Authentication auth) {
        return ApiResponse.ok(ai.call("add", q, auth.getName(), ""));
    }

    // 编辑时将路径 ID 和表单分开，Python 重新计算正文向量并同步写入。
    @PutMapping("/knowledge/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> edit(@PathVariable long id, @Valid @RequestBody KnowledgeReq q) {
        return ApiResponse.ok(ai.call("edit", Map.of("id", id, "item", q), "", ""));
    }

    // 删除单条知识记录，无需调用向量模型。
    @DeleteMapping("/knowledge/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> del(@PathVariable long id) {
        return ApiResponse.ok(ai.call("remove", Map.of("id", id), "", ""));
    }

    // 发送原始查询词和条数，向量生成与余弦距离排序交由 Python 处理。
    @GetMapping("/knowledge/search")
    ApiResponse<?> search(@RequestParam String q, @RequestParam(defaultValue = "5") int limit) {
        return ApiResponse.ok(ai.call("search", Map.of("q", q, "limit", limit), "", ""));
    }

    // 列表仅返回密钥是否存在的标志，供设置页展示掩码。
    @GetMapping("/settings")
    @PreAuthorize("hasAuthority('ai:settings')")
    ApiResponse<?> settings() {
        return ApiResponse.ok(ai.call("settings", Map.of(), "", ""));
    }

    // 管理员提交的配置由 Python 加密保存。切换启用项与新增配置位于同一事务。
    @PostMapping("/settings")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> addConfig(@Valid @RequestBody ConfigReq q) {
        return ApiResponse.ok(ai.call("new_config", q, "", ""));
    }

    // 留空或传回掩码时保留旧密钥，避免浏览器编辑其他字段时覆盖它。
    @PutMapping("/settings/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> editConfig(@PathVariable long id, @Valid @RequestBody ConfigReq q) {
        return ApiResponse.ok(ai.call("update_config", Map.of("id", id, "item", q), "", ""));
    }

    // Python 在事务内检查目标状态，禁止直接删除启用项。
    @DeleteMapping("/settings/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> delConfig(@PathVariable long id) {
        return ApiResponse.ok(ai.call("delete_config", Map.of("id", id), "", ""));
    }

    // 使用数据库已启用配置实际请求聊天服务，返回模型名及耗时。
    @PostMapping("/settings/test/chat")
    @PreAuthorize("hasAuthority('ai:settings')")
    ApiResponse<?> testChat() {
        return ApiResponse.ok(ai.call("test_chat", Map.of(), "", ""));
    }

    // 验证本地或远端向量服务，返回实际维度及耗时。
    @PostMapping("/settings/test/vector")
    @PreAuthorize("hasAuthority('ai:settings')")
    ApiResponse<?> testVector() {
        return ApiResponse.ok(ai.call("test_vector", Map.of(), "", ""));
    }

}
