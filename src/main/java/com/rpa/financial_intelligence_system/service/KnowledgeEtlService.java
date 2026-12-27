// [AI-MIG v1.0.1 | 2026-12-27] 任务边界为 Java 读取原文件并解析，Python 生成索引和更新成功状态。
package com.rpa.financial_intelligence_system.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 独立的异步 ETL 入口，避免同一 Service 内部调用导致 @Async 失效。 */
@Service
public class KnowledgeEtlService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeEtlService.class);
    private final JdbcClient jdbc;
    private final KnowledgeParserService parser;
    private final AiService ai;

    public KnowledgeEtlService(JdbcClient jdbc, KnowledgeParserService parser, AiService ai) {
        this.jdbc = jdbc;
        this.parser = parser;
        this.ai = ai;
    }

    /**
     * 异步执行文档解析与向量化：抽取文本、生成父子切片并逐条写入 Embedding。
     * 处理状态依次为 PROCESSING -> COMPLETED / FAILED。
     */
    // 在文档任务线程池中等待索引完成，避免上传请求长时间占用 Servlet 线程。
    @Async("ragTaskExecutor")
    public void processAsync(long documentId) {
        long start = System.currentTimeMillis();
        try {
            log.info("开始知识库文档 ETL，documentId={}", documentId);
            jdbc.sql("UPDATE knowledge_document SET status='PROCESSING',error_message=NULL,updated_at=now() "
                            + "WHERE id=:id")
                    .param("id", documentId).update();
            Map<String, Object> document = jdbc.sql("SELECT * FROM knowledge_document WHERE id=:id")
                    .param("id", documentId).query().singleRow();
            Map<String, Object> file = jdbc.sql("SELECT * FROM sys_file WHERE id=:id AND status='ACTIVE'")
                    .param("id", document.get("file_id")).query().singleRow();
            // 按页提取文本，保留页码供检索引用。原文件路径与存储凭据留在 Java。
            List<KnowledgeParserService.ParsedPage> pages = parser.parse(file);
            if (pages.isEmpty()) {
                throw new IllegalArgumentException("文档未提取到有效文本");
            }

            // Python 提交索引事务后返回父块和子块数量。这里无需重复写入 COMPLETED。
            var counts = ai.index(documentId, pages);
            log.info("知识库文档 ETL 完成，documentId={} 页数={} 切片={} cost={}ms",
                    documentId, pages.size(), counts, System.currentTimeMillis() - start);
        // 解析、调用或索引失败时记录错误并尝试标为 FAILED，供页面展示及重新处理。
        } catch (Exception e) {
            String message = Optional.ofNullable(e.getMessage()).orElse("文档解析或向量化失败");
            log.error("知识库文档 ETL 失败，documentId={}: {}", documentId, message, e);
            try {
                jdbc.sql("UPDATE knowledge_document SET status='FAILED',error_message=:error,updated_at=now() "
                                + "WHERE id=:id")
                        .param("error", message.substring(0, Math.min(1000, message.length())))
                        .param("id", documentId).update();
            } catch (Exception updateError) {
                log.error("知识库文档状态更新失败，documentId={}", documentId, updateError);
            }
        }
    }

}
