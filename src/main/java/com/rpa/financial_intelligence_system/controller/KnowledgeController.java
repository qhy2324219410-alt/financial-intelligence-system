package com.rpa.financial_intelligence_system.controller;

import com.rpa.financial_intelligence_system.common.ApiResponse;
import com.rpa.financial_intelligence_system.service.KnowledgeDocumentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

/**
 * RAG 知识库控制器：知识库集合、文档解析、父子切片和状态管理。
 */
@Tag(name = "RAG 知识库", description = "知识库集合、文档解析、父子切片和状态管理")
@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeController.class);

    private final KnowledgeDocumentService knowledge;
    private final JdbcClient jdbc;

    public KnowledgeController(KnowledgeDocumentService knowledge, JdbcClient jdbc) {
        this.knowledge = knowledge;
        this.jdbc = jdbc;
    }

    /**
     * 知识库创建/修改表单。
     */
    record BaseReq(@NotBlank @Size(max = 120) String name, @Size(max = 500) String description,
                   String permissionType) {
    }

    /**
     * 查询当前用户可访问的知识库列表。
     */
    @Operation(summary = "查询可访问的知识库")
    @GetMapping("/bases")
    @PreAuthorize("hasAuthority('ai:knowledge:list')")
    ApiResponse<?> bases(Authentication auth) {
        return ApiResponse.ok(knowledge.bases(uid(auth)));
    }

    /**
     * 新建知识库。
     */
    @Operation(summary = "新建知识库")
    @PostMapping("/bases")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> createBase(@Valid @RequestBody BaseReq req, Authentication auth) {
        long id = knowledge.createBase(req.name(), req.description(), req.permissionType(), uid(auth));
        log.info("创建知识库接口完成 user={} baseId={} name={}", auth.getName(), id, req.name());
        return ApiResponse.ok(Map.of("id", id));
    }

    /**
     * 修改知识库名称、描述和权限范围。
     */
    @Operation(summary = "修改知识库")
    @PutMapping("/bases/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> updateBase(@PathVariable long id, @Valid @RequestBody BaseReq req, Authentication auth) {
        knowledge.updateBase(id, req.name(), req.description(), req.permissionType(), uid(auth));
        log.info("修改知识库接口完成 user={} baseId={} name={}", auth.getName(), id, req.name());
        return ApiResponse.ok();
    }

    /**
     * 删除知识库及其文档切片。
     */
    @Operation(summary = "删除知识库及其文档切片")
    @DeleteMapping("/bases/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> deleteBase(@PathVariable long id, Authentication auth) {
        knowledge.deleteBase(id, uid(auth));
        log.info("删除知识库接口完成 user={} baseId={}", auth.getName(), id);
        return ApiResponse.ok();
    }

    /**
     * 查询指定知识库下的文档及解析状态。
     */
    @Operation(summary = "查询知识库文档及解析状态")
    @GetMapping("/bases/{id}/documents")
    @PreAuthorize("hasAuthority('ai:knowledge:list')")
    ApiResponse<?> documents(@PathVariable long id, Authentication auth) {
        return ApiResponse.ok(knowledge.documents(id, uid(auth)));
    }

    /**
     * 上传文档并异步解析、切片、向量化。
     */
    @Operation(summary = "上传文档并异步解析、切片、向量化")
    @PostMapping(value = "/bases/{id}/documents", consumes = "multipart/form-data")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> upload(@PathVariable long id, @RequestPart("file") MultipartFile file,
                          Authentication auth) throws Exception {
        long documentId = knowledge.upload(id, file, uid(auth));
        log.info("上传知识库文档接口完成 user={} baseId={} documentId={} filename={}",
                auth.getName(), id, documentId, file.getOriginalFilename());
        return ApiResponse.ok(Map.of("id", documentId, "status", "PENDING"));
    }

    /**
     * 重新处理失败或已完成的文档。
     */
    @Operation(summary = "重新处理失败或已完成的文档")
    @PostMapping("/documents/{id}/reprocess")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> reprocess(@PathVariable long id, Authentication auth) {
        knowledge.reprocess(id, uid(auth));
        log.info("重新处理知识库文档接口完成 user={} documentId={}", auth.getName(), id);
        return ApiResponse.ok();
    }

    /**
     * 查询文档父块和子块预览。
     */
    @Operation(summary = "查询文档父块和子块预览")
    @GetMapping("/documents/{id}/chunks")
    @PreAuthorize("hasAuthority('ai:knowledge:list')")
    ApiResponse<?> chunks(@PathVariable long id, @RequestParam(defaultValue = "") String type,
                          Authentication auth) {
        return ApiResponse.ok(knowledge.chunks(id, uid(auth), type));
    }

    /**
     * 根据当前登录用户名获取用户 ID。
     */
    private long uid(Authentication auth) {
        return jdbc.sql("SELECT id FROM sys_user WHERE username=:username")
                .param("username", auth.getName()).query(Long.class).single();
    }

}
