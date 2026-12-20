package com.rpa.financial_intelligence_system.controller;

import com.rpa.financial_intelligence_system.common.ApiResponse;
import com.rpa.financial_intelligence_system.service.OfficePreviewService;
import com.rpa.financial_intelligence_system.service.StorageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

/**
 * 文件中心控制器：本地与 MinIO/S3 文件存储、上传下载和文件管理。
 */
@Tag(name = "文件中心", description = "本地与 MinIO/S3 文件存储、上传下载和文件管理")
@RestController
@RequestMapping("/api")
public class FileController {

    private static final Logger log = LoggerFactory.getLogger(FileController.class);

    private final JdbcClient jdbc;
    private final StorageService storage;
    private final OfficePreviewService officePreview;

    public FileController(JdbcClient jdbc, StorageService storage, OfficePreviewService officePreview) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.officePreview = officePreview;
    }

    /**
     * 文件存储设置表单。
     */
    record StorageReq(@NotBlank String storageType, String localPath, String minioEndpoint,
                      String minioAccessKey, String minioSecretKey, String minioBucket, String minioRegion) {
    }

    /**
     * 查询当前文件存储设置（不返回明文密钥）。
     */
    @Operation(summary = "查询文件存储设置")
    @GetMapping("/storage/settings")
    @PreAuthorize("hasAuthority('storage:settings')")
    ApiResponse<?> settings() {
        return ApiResponse.ok(storage.settings());
    }

    /**
     * 保存文件存储设置。
     */
    @Operation(summary = "保存文件存储设置")
    @PutMapping("/storage/settings")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> save(@Valid @RequestBody StorageReq q, Authentication a) {
        long userId = uid(a);
        storage.save(q.storageType(), q.localPath(), q.minioEndpoint(), q.minioAccessKey(),
                q.minioSecretKey(), q.minioBucket(), q.minioRegion(), userId);
        log.info("保存存储设置 type={} localPath={} minioEndpoint={} bucket={} user={}",
                q.storageType(), q.localPath(), q.minioEndpoint(), q.minioBucket(), a.getName());
        return ApiResponse.ok();
    }

    /**
     * 测试当前存储连接是否可用。
     */
    @Operation(summary = "测试当前存储连接")
    @PostMapping("/storage/settings/test")
    @PreAuthorize("hasAuthority('storage:settings')")
    ApiResponse<?> test() {
        return ApiResponse.ok(storage.test());
    }

    /**
     * 分页关键字查询有效文件列表。
     */
    @Operation(summary = "文件列表")
    @GetMapping("/files")
    @PreAuthorize("hasAuthority('file:list')")
    ApiResponse<?> files(@RequestParam(defaultValue = "") String keyword) {
        return ApiResponse.ok(jdbc.sql("SELECT f.*,u.nickname uploader_name FROM sys_file f "
                        + "LEFT JOIN sys_user u ON u.id=f.uploader_id WHERE f.status='ACTIVE' "
                        + "AND (:k='' OR f.original_name ILIKE '%'||:k||'%') ORDER BY f.id DESC")
                .param("k", keyword).query().listOfRows());
    }

    /**
     * 上传文件到当前存储介质并写入文件表。
     */
    @Operation(summary = "上传文件")
    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('file:list')")
    ApiResponse<?> upload(@RequestPart("file") MultipartFile file, Authentication a) throws Exception {
        var saved = storage.upload(file, uid(a));
        log.info("上传文件接口完成 user={} fileId={} name={} size={}",
                a.getName(), saved.get("id"), saved.get("name"), saved.get("size"));
        return ApiResponse.ok(saved);
    }

    /**
     * 以附件形式下载文件。
     */
    @Operation(summary = "下载文件")
    @GetMapping("/files/{id}/download")
    @PreAuthorize("hasAuthority('file:list')")
    ResponseEntity<Resource> download(@PathVariable long id) throws Exception {
        var f = file(id);
        log.info("下载文件 fileId={} name={} storageType={}", id, f.get("original_name"), f.get("storage_type"));
        String name = URLEncoder.encode((String) f.get("original_name"), StandardCharsets.UTF_8)
                .replace("+", "%20");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(Optional.ofNullable((String) f.get("content_type"))
                        .orElse("application/octet-stream")))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + name)
                .contentLength(((Number) f.get("size_bytes")).longValue())
                .body(storage.download(f));
    }

    /**
     * 在线预览文件原文。
     */
    @Operation(summary = "在线预览文件原文")
    @GetMapping("/files/{id}/preview")
    @PreAuthorize("hasAuthority('file:list')")
    ResponseEntity<Resource> preview(@PathVariable long id) throws Exception {
        var f = file(id);
        log.info("在线预览文件 fileId={} name={}", id, f.get("original_name"));
        String name = URLEncoder.encode((String) f.get("original_name"), StandardCharsets.UTF_8)
                .replace("+", "%20");
        return ResponseEntity.ok()
                .contentType(safeType((String) f.get("content_type")))
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + name)
                .header("X-Content-Type-Options", "nosniff")
                .contentLength(((Number) f.get("size_bytes")).longValue())
                .body(storage.download(f));
    }

    /**
     * 将 Word、Excel、PPT 转为 PDF 预览。
     */
    @Operation(summary = "将 Word、Excel、PPT 转为 PDF 预览")
    @GetMapping(value = "/files/{id}/preview-pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("hasAuthority('file:list')")
    ResponseEntity<Resource> previewPdf(@PathVariable long id) throws Exception {
        var f = file(id);
        if (!officePreview.supports((String) f.get("original_name"))) {
            log.warn("文件不支持 Office 转 PDF 预览 fileId={} name={}", id, f.get("original_name"));
            throw new IllegalArgumentException("该文件类型无需 Office 转换");
        }
        log.info("Office 转 PDF 预览开始 fileId={} name={}", id, f.get("original_name"));
        var pdf = officePreview.pdf(f);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .header("X-Content-Type-Options", "nosniff")
                .contentLength(pdf.contentLength())
                .body(pdf);
    }

    /**
     * 删除文件（逻辑删除并清理预览缓存）。
     */
    @Operation(summary = "删除文件")
    @DeleteMapping("/files/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> delete(@PathVariable long id) throws Exception {
        var f = file(id);
        storage.delete(f);
        officePreview.evict(id);
        log.info("删除文件完成 fileId={} name={}", id, f.get("original_name"));
        return ApiResponse.ok();
    }

    /**
     * 查询有效文件记录，不存在时抛出业务异常。
     */
    private Map<String, Object> file(long id) {
        var rows = jdbc.sql("SELECT * FROM sys_file WHERE id=:id AND status='ACTIVE'")
                .param("id", id).query().listOfRows();
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("文件不存在");
        }
        return rows.getFirst();
    }

    /**
     * 解析 MIME 类型，非法值回退为二进制流。
     */
    private MediaType safeType(String value) {
        try {
            return MediaType.parseMediaType(Optional.ofNullable(value).filter(v -> !v.isBlank())
                    .orElse("application/octet-stream"));
        } catch (Exception e) {
            log.debug("无法解析文件 Content-Type，回退为二进制流 value={}", value);
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    /**
     * 根据当前登录用户名获取用户 ID。
     */
    private long uid(Authentication a) {
        return jdbc.sql("SELECT id FROM sys_user WHERE username=:u")
                .param("u", a.getName()).query(Long.class).single();
    }

}
