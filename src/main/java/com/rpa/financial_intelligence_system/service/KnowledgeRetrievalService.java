package com.rpa.financial_intelligence_system.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** pgvector + PostgreSQL 全文检索 + RRF 融合检索服务。 */
@Service
public class KnowledgeRetrievalService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetrievalService.class);

    /** RRF（Reciprocal Rank Fusion）平滑常数。 */
    private static final int RRF_K = 60;

    private final JdbcClient jdbc;
    private final AiService ai;

    public KnowledgeRetrievalService(JdbcClient jdbc, AiService ai) {
        this.jdbc = jdbc;
        this.ai = ai;
    }

    /**
     * 混合检索：分别取向量相似度 TopN 与全文检索 TopN，按父块聚合 RRF 分数后返回 TopK 父块。
     *
     * @param baseIds 目标知识库 ID 集合
     * @param userId  当前用户 ID（用于权限过滤）
     * @param query   用户问题
     * @param topK    返回的父块数量
     */
    public List<Map<String, Object>> search(List<Long> baseIds, long userId, String query, int topK) {
        if (baseIds == null || baseIds.isEmpty() || query == null || query.isBlank()) {
            return List.of();
        }
        long start = System.currentTimeMillis();
        List<Long> bases = baseIds.stream().filter(Objects::nonNull).distinct().toList();
        int limit = Math.min(Math.max(topK * 4, 8), 60);
        log.debug("开始知识库混合检索 userId={} bases={} topK={} queryLength={}",
                userId, bases, topK, query.length());
        String vector = ai.embedding(query).toString();

        // 向量召回：仅针对 CHILD 切片按余弦距离排序
        var vectorRows = jdbc.sql("""
                SELECT c.id,c.parent_chunk_id,c.content,c.page_number,
                       1-(c.embedding <=> cast(:vector AS vector)) similarity
                FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id
                JOIN knowledge_base kb ON kb.id=d.knowledge_base_id
                LEFT JOIN sys_user owner ON owner.id=kb.created_by JOIN sys_user viewer ON viewer.id=:userId
                WHERE c.chunk_type='CHILD' AND c.embedding IS NOT NULL AND d.status='COMPLETED'
                  AND kb.id IN (:baseIds)
                  AND (kb.permission_type='PUBLIC' OR kb.created_by=:userId OR
                       (kb.permission_type='DEPARTMENT' AND owner.department_id=viewer.department_id))
                ORDER BY c.embedding <=> cast(:vector AS vector) LIMIT :limit
                """).param("vector", vector).param("userId", userId).param("baseIds", bases)
                .param("limit", limit).query().listOfRows();

        // 关键词召回：全文索引匹配或 ILIKE 子串匹配
        var keywordRows = jdbc.sql("""
                SELECT c.id,c.parent_chunk_id,c.content,c.page_number,
                       ts_rank_cd(c.search_vector, websearch_to_tsquery('simple', :query)) keyword_score
                FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id
                JOIN knowledge_base kb ON kb.id=d.knowledge_base_id
                LEFT JOIN sys_user owner ON owner.id=kb.created_by JOIN sys_user viewer ON viewer.id=:userId
                WHERE c.chunk_type='CHILD' AND d.status='COMPLETED' AND kb.id IN (:baseIds)
                  AND (c.search_vector @@ websearch_to_tsquery('simple', :query) OR c.content ILIKE '%'||:query||'%')
                  AND (kb.permission_type='PUBLIC' OR kb.created_by=:userId OR
                       (kb.permission_type='DEPARTMENT' AND owner.department_id=viewer.department_id))
                ORDER BY keyword_score DESC LIMIT :limit
                """).param("query", query.trim()).param("userId", userId).param("baseIds", bases)
                .param("limit", limit).query().listOfRows();

        // 按父块 ID 融合两路召回排名：score += 1 / (RRF_K + rank)
        Map<Long, Fusion> fusion = new HashMap<>();
        for (int i = 0; i < vectorRows.size(); i++) {
            Map<String, Object> row = vectorRows.get(i);
            long parentId = ((Number) row.get("parent_chunk_id")).longValue();
            var item = fusion.computeIfAbsent(parentId, Fusion::new);
            item.score += 1d / (RRF_K + i + 1);
            item.vectorSimilarity = Math.max(item.vectorSimilarity, number(row.get("similarity")));
            item.childId = ((Number) row.get("id")).longValue();
        }
        for (int i = 0; i < keywordRows.size(); i++) {
            Map<String, Object> row = keywordRows.get(i);
            long parentId = ((Number) row.get("parent_chunk_id")).longValue();
            var item = fusion.computeIfAbsent(parentId, Fusion::new);
            item.score += 1d / (RRF_K + i + 1);
            item.keywordScore = Math.max(item.keywordScore, number(row.get("keyword_score")));
            item.childId = ((Number) row.get("id")).longValue();
        }
        if (fusion.isEmpty()) {
            log.info("知识库混合检索完成 userId={} bases={} 向量召回={} 关键词召回={} 融合返回=0 cost={}ms",
                    userId, bases, vectorRows.size(), keywordRows.size(), System.currentTimeMillis() - start);
            return List.of();
        }

        var ranked = fusion.values().stream()
                .sorted(Comparator.comparingDouble((Fusion x) -> x.score).reversed())
                .limit(topK).toList();
        List<Long> parentIds = ranked.stream().map(x -> x.parentId).toList();

        // 补全父块内容及所属文档、知识库元数据
        var parents = jdbc.sql("""
                SELECT p.id parent_id,p.content,p.page_number,p.metadata,
                       d.id document_id,d.original_name,d.file_id,
                       kb.id knowledge_base_id,kb.name knowledge_base_name
                FROM knowledge_chunk p JOIN knowledge_document d ON d.id=p.document_id
                JOIN knowledge_base kb ON kb.id=d.knowledge_base_id
                WHERE p.id IN (:parentIds)
                """).param("parentIds", parentIds).query().listOfRows();
        Map<Long, Map<String, Object>> parentMap = new HashMap<>();
        parents.forEach(row -> parentMap.put(((Number) row.get("parent_id")).longValue(), row));

        var result = new ArrayList<Map<String, Object>>();
        for (Fusion item : ranked) {
            Map<String, Object> parent = parentMap.get(item.parentId);
            if (parent == null) {
                continue;
            }
            var hit = new LinkedHashMap<String, Object>();
            hit.put("chunkId", item.parentId);
            hit.put("matchedChildId", item.childId);
            hit.put("content", parent.get("content"));
            hit.put("pageNumber", parent.get("page_number"));
            hit.put("documentId", parent.get("document_id"));
            hit.put("documentName", parent.get("original_name"));
            hit.put("fileId", parent.get("file_id"));
            hit.put("knowledgeBaseId", parent.get("knowledge_base_id"));
            hit.put("knowledgeBaseName", parent.get("knowledge_base_name"));
            hit.put("fusedScore", item.score);
            hit.put("vectorSimilarity", item.vectorSimilarity);
            hit.put("keywordScore", item.keywordScore);
            result.add(hit);
        }
        log.info("知识库混合检索完成 userId={} bases={} 向量召回={} 关键词召回={} 融合返回={} cost={}ms",
                userId, bases, vectorRows.size(), keywordRows.size(), result.size(),
                System.currentTimeMillis() - start);
        return result;
    }

    /** 将数值对象安全转换为 double，非数字返回 0。 */
    private double number(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0d;
    }

    /**
     * 单个父块的融合得分累加器。
     */
    private static final class Fusion {
        private final long parentId;
        private long childId;
        private double score;
        private double vectorSimilarity;
        private double keywordScore;

        private Fusion(long parentId) {
            this.parentId = parentId;
        }
    }

}
