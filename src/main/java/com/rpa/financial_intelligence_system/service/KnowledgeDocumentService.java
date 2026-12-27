// [AI-MIG v1.0.1 | 2026-12-27] 管理文档元数据、访问权限及任务安排。切片与向量写入集中到 Python indexing.py。
package com.rpa.financial_intelligence_system.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** 知识库集合、文档 ETL 和父子切片管理。 */
@Service
public class KnowledgeDocumentService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeDocumentService.class);

    private final JdbcClient jdbc;
    private final StorageService storage;
    // 独立 Spring Bean 确保异步代理生效，上传和重新处理共用同一个任务入口。
    private final KnowledgeEtlService etl;

    public KnowledgeDocumentService(JdbcClient jdbc, StorageService storage,
                                    KnowledgeEtlService etl) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.etl = etl;
    }

    /**
     * 查询当前用户有权访问的知识库（公开、本人创建或同部门可见），并统计文档数量。
     */
    public List<Map<String, Object>> bases(long userId) {
        return jdbc.sql("""
                SELECT kb.id,kb.name,kb.description,kb.permission_type,kb.created_by,kb.created_at,kb.updated_at,
                       u.nickname creator_name,
                       count(d.id) document_count,
                       count(d.id) FILTER (WHERE d.status='COMPLETED') completed_document_count
                FROM knowledge_base kb LEFT JOIN sys_user u ON u.id=kb.created_by
                LEFT JOIN knowledge_document d ON d.knowledge_base_id=kb.id
                WHERE kb.permission_type='PUBLIC' OR kb.created_by=:uid
                   OR (kb.permission_type='DEPARTMENT' AND EXISTS (
                     SELECT 1 FROM sys_user owner JOIN sys_user viewer ON viewer.id=:uid
                     WHERE owner.id=kb.created_by AND owner.department_id=viewer.department_id))
                GROUP BY kb.id,u.nickname ORDER BY kb.updated_at DESC,kb.id DESC
                """).param("uid", userId).query().listOfRows();
    }

    /**
     * 新建知识库，权限类型默认 PRIVATE。
     */
    @Transactional
    public long createBase(String name, String description, String permissionType, long userId) {
        String permission = normalizePermission(permissionType);
        long id = jdbc.sql("INSERT INTO knowledge_base(name,description,permission_type,created_by) "
                        + "VALUES(:n,:d,:p,:u) RETURNING id")
                .param("n", name.trim()).param("d", description).param("p", permission).param("u", userId)
                .query(Long.class).single();
        log.info("创建知识库 baseId={} name={} permission={} userId={}", id, name.trim(), permission, userId);
        return id;
    }

    /**
     * 修改知识库信息（仅创建者可写）。
     */
    @Transactional
    public void updateBase(long id, String name, String description, String permissionType, long userId) {
        ensureBase(id, userId, true);
        String permission = normalizePermission(permissionType);
        jdbc.sql("UPDATE knowledge_base SET name=:n,description=:d,permission_type=:p,updated_at=now() "
                        + "WHERE id=:id")
                .param("n", name.trim()).param("d", description).param("p", permission)
                .param("id", id).update();
        log.info("修改知识库 baseId={} name={} permission={} userId={}", id, name.trim(), permission, userId);
    }

    /**
     * 删除知识库（数据库外键级联删除文档与切片）。
     */
    @Transactional
    public void deleteBase(long id, long userId) {
        ensureBase(id, userId, true);
        jdbc.sql("DELETE FROM knowledge_base WHERE id=:id").param("id", id).update();
        log.info("删除知识库 baseId={} userId={}", id, userId);
    }

    /**
     * 查询知识库下的文档列表及解析状态。
     */
    public List<Map<String, Object>> documents(long baseId, long userId) {
        ensureBase(baseId, userId, false);
        return jdbc.sql("""
                SELECT d.id,d.knowledge_base_id,d.file_id,d.original_name,d.status,d.parser_type,d.error_message,
                       d.chunk_total,d.parent_chunk_total,d.child_chunk_total,d.created_by,d.created_at,d.updated_at,
                       f.content_type,f.size_bytes,u.nickname creator_name
                FROM knowledge_document d JOIN sys_file f ON f.id=d.file_id LEFT JOIN sys_user u ON u.id=d.created_by
                WHERE d.knowledge_base_id=:baseId ORDER BY d.updated_at DESC,d.id DESC
                """).param("baseId", baseId).query().listOfRows();
    }

    /**
     * 上传文档：保存文件、创建 PENDING 文档记录并触发异步解析；失败时回滚已保存文件。
     */
    public long upload(long baseId, MultipartFile file, long userId) throws Exception {
        ensureBase(baseId, userId, true);
        log.info("上传知识库文档 baseId={} userId={} filename={} size={}",
                baseId, userId, file.getOriginalFilename(), file.getSize());
        Map<String, Object> saved = storage.upload(file, userId);
        long fileId = ((Number) saved.get("id")).longValue();
        String originalName = String.valueOf(saved.get("name"));
        try {
            long documentId = jdbc.sql("""
                    INSERT INTO knowledge_document(knowledge_base_id,file_id,original_name,status,parser_type,created_by)
                    VALUES(:baseId,:fileId,:name,'PENDING',:parser,:uid) RETURNING id
                    """).param("baseId", baseId).param("fileId", fileId).param("name", originalName)
                    .param("parser", extension(originalName)).param("uid", userId)
                    .query(Long.class).single();
            etl.processAsync(documentId);
            log.info("知识库文档已创建并提交异步解析 documentId={} baseId={} fileId={}",
                    documentId, baseId, fileId);
            return documentId;
        } catch (Exception e) {
            log.error("创建知识库文档失败，准备清理已上传文件 baseId={} fileId={}: {}", baseId, fileId, e.getMessage(), e);
            // 文档记录创建失败时清理已上传的物理文件
            try {
                storage.delete(jdbc.sql("SELECT * FROM sys_file WHERE id=:id").param("id", fileId)
                        .query().singleRow());
            } catch (Exception cleanupError) {
                log.warn("清理知识库上传文件失败 fileId={}: {}", fileId, cleanupError.getMessage());
            }
            throw e;
        }
    }

    /**
     * 重新处理文档：重置状态后再次触发异步 ETL。
     */
    // 重建前仅重置文档状态。旧切片由 Python 在新向量全部就绪后，在一个事务中替换。
    public void reprocess(long documentId, long userId) {
        Map<String, Object> document = document(documentId, userId, true);
        jdbc.sql("UPDATE knowledge_document SET status='PENDING',error_message=NULL,updated_at=now() WHERE id=:id")
                .param("id", documentId).update();
        etl.processAsync(documentId);
        log.info("重新提交知识库文档解析 documentId={} userId={}", documentId, userId);
    }

    /**
     * 查询文档切片，可按 PARENT/CHILD 类型过滤。
     */
    // 查询 Python 已入库的父子切片，先借助 document 方法检查当前用户访问权限。
    public List<Map<String, Object>> chunks(long documentId, long userId, String type) {
        Map<String, Object> document = document(documentId, userId, false);
        String filter = "";
        if ("PARENT".equalsIgnoreCase(type) || "CHILD".equalsIgnoreCase(type)) {
            filter = " AND c.chunk_type=:type";
        }
        var query = jdbc.sql("""
                SELECT c.id,c.document_id,c.parent_chunk_id,c.chunk_type,c.chunk_index,c.page_number,c.content,
                       c.token_count,c.embedding IS NOT NULL has_embedding,c.metadata,c.created_at
                FROM knowledge_chunk c WHERE c.document_id=:documentId
                """ + filter + " ORDER BY c.chunk_type DESC,c.chunk_index LIMIT 2000")
                .param("documentId", documentId);
        if (!filter.isBlank()) {
            query.param("type", type.toUpperCase(Locale.ROOT));
        }
        return query.query().listOfRows();
    }

    /**
     * 读取文档并校验所属知识库的访问/写入权限。
     */
    private Map<String, Object> document(long documentId, long userId, boolean writable) {
        var rows = jdbc.sql("""
                SELECT d.*,kb.created_by base_creator,kb.permission_type FROM knowledge_document d
                JOIN knowledge_base kb ON kb.id=d.knowledge_base_id WHERE d.id=:id
                """).param("id", documentId).query().listOfRows();
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("知识库文档不存在");
        }
        Map<String, Object> row = rows.getFirst();
        ensureBase(((Number) row.get("knowledge_base_id")).longValue(), userId, writable);
        return row;
    }

    /**
     * 校验知识库是否存在及当前用户的访问权限；writable 为 true 时要求必须是创建者。
     */
    private void ensureBase(long baseId, long userId, boolean writable) {
        var rows = jdbc.sql("""
                SELECT kb.id,kb.created_by,kb.permission_type,owner.department_id owner_department,viewer.department_id viewer_department
                FROM knowledge_base kb LEFT JOIN sys_user owner ON owner.id=kb.created_by JOIN sys_user viewer ON viewer.id=:uid
                WHERE kb.id=:id
                """).param("id", baseId).param("uid", userId).query().listOfRows();
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("知识库不存在");
        }
        Map<String, Object> row = rows.getFirst();
        boolean owner = Objects.equals(((Number) row.get("created_by")).longValue(), userId);
        boolean department = "DEPARTMENT".equals(row.get("permission_type"))
                && Objects.equals(row.get("owner_department"), row.get("viewer_department"));
        boolean allowed = owner || "PUBLIC".equals(row.get("permission_type")) || department;
        if (!allowed || (writable && !owner)) {
            throw new IllegalArgumentException("无权访问或修改该知识库");
        }
    }

    /** 规范化知识库权限类型为 PRIVATE / DEPARTMENT / PUBLIC。 */
    private String normalizePermission(String value) {
        String p = Optional.ofNullable(value).orElse("PRIVATE").toUpperCase(Locale.ROOT);
        if (!Set.of("PRIVATE", "DEPARTMENT", "PUBLIC").contains(p)) {
            throw new IllegalArgumentException("知识库权限类型不合法");
        }
        return p;
    }

    /** 提取小写扩展名（不含点），无扩展名返回空串。 */
    private String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

}
