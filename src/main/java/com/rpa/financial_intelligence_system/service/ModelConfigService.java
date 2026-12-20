package com.rpa.financial_intelligence_system.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 模型服务配置管理：启用的配置读取、密钥加解密与配置增删改。
 */
@Service
public class ModelConfigService {

    private static final Logger log = LoggerFactory.getLogger(ModelConfigService.class);

    /**
     * 运行时使用的模型配置（密钥已解密）。
     */
    public record Config(long id, String name, String provider, String chatApiUrl, String chatApiKey,
                         String chatModel, double temperature, int maxTokens, String vectorBaseUrl,
                         String vectorApiPath, String vectorApiKey, String embeddingModel,
                         int embeddingDimensions, int vectorConcurrency, boolean enabled) {
    }

    private final JdbcClient jdbc;
    private final SecretCryptoService crypto;
    private final String envKey;

    public ModelConfigService(JdbcClient jdbc, SecretCryptoService crypto,
                              @Value("${app.ai.api-key:}") String envKey) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.envKey = envKey;
    }

    /**
     * 读取当前启用的模型配置；若数据库未配置密钥则回退到环境变量密钥。
     */
    public Config active() {
        var rows = jdbc.sql("SELECT * FROM ai_model_config WHERE enabled ORDER BY id LIMIT 1")
                .query().listOfRows();
        if (rows.isEmpty()) {
            log.warn("没有启用的模型配置，无法读取模型参数");
            throw new IllegalArgumentException("没有启用的模型配置，请管理员先在模型设置中启用服务");
        }
        var r = rows.getFirst();
        String chatKey = crypto.decrypt((String) r.get("chat_api_key_encrypted"));
        String vectorKey = crypto.decrypt((String) r.get("vector_api_key_encrypted"));
        if (chatKey.isBlank()) {
            chatKey = envKey;
        }
        if (vectorKey.isBlank()) {
            vectorKey = envKey;
        }
        return map(r, chatKey, vectorKey);
    }

    /**
     * 查询配置列表（不返回明文密钥，仅返回是否已配置标记）。
     */
    public List<Map<String, Object>> list() {
        return jdbc.sql("SELECT id,name,provider,chat_api_url,chat_model,temperature,max_tokens,"
                        + "vector_base_url,vector_api_path,embedding_model,embedding_dimensions,"
                        + "vector_concurrency,enabled,chat_api_key_encrypted IS NOT NULL has_chat_api_key,"
                        + "vector_api_key_encrypted IS NOT NULL has_vector_api_key,updated_at "
                        + "FROM ai_model_config ORDER BY id")
                .query().listOfRows();
    }

    /**
     * 新增或更新模型配置；启用新配置时会自动停用其他配置。
     */
    @Transactional
    public long save(Long id, String name, String provider, String chatApiUrl, String chatApiKey,
                     String chatModel, Double temperature, Integer maxTokens, String vectorBaseUrl,
                     String vectorApiPath, String vectorApiKey, String embeddingModel, Integer dimensions,
                     Integer concurrency, Boolean enabled) {
        if (dimensions == null || dimensions != 1024) {
            throw new IllegalArgumentException("当前知识库向量维度固定为 1024");
        }
        // 同一时间只允许一条启用配置
        if (enabled == null || enabled) {
            if (id == null) {
                jdbc.sql("UPDATE ai_model_config SET enabled=FALSE").update();
            } else {
                jdbc.sql("UPDATE ai_model_config SET enabled=FALSE WHERE id<>:id").param("id", id).update();
            }
        }
        // 仅当传入新密钥（非掩码值）时才重新加密
        String chatEncrypted = isNewKey(chatApiKey) ? crypto.encrypt(chatApiKey) : null;
        String vectorEncrypted = isNewKey(vectorApiKey) ? crypto.encrypt(vectorApiKey) : null;
        if (id == null) {
            long newId = jdbc.sql("INSERT INTO ai_model_config(name,provider,chat_api_url,chat_api_key_encrypted,"
                            + "chat_model,temperature,max_tokens,vector_base_url,vector_api_path,"
                            + "vector_api_key_encrypted,embedding_model,embedding_dimensions,"
                            + "vector_concurrency,enabled) "
                            + "VALUES(:n,:p,:cu,:ck,:cm,:t,:mt,:vu,:vp,:vk,:em,:d,:vc,:on) RETURNING id")
                    .param("n", name).param("p", provider).param("cu", cleanUrl(chatApiUrl))
                    .param("ck", chatEncrypted).param("cm", chatModel).param("t", temperature)
                    .param("mt", maxTokens).param("vu", cleanUrl(vectorBaseUrl))
                    .param("vp", cleanPath(vectorApiPath)).param("vk", vectorEncrypted)
                    .param("em", embeddingModel).param("d", dimensions).param("vc", concurrency)
                    .param("on", enabled == null || enabled).query(Long.class).single();
            log.info("新增模型配置 id={} name={} provider={} chatModel={} chatApiUrl={} enabled={}",
                    newId, name, provider, chatModel, cleanUrl(chatApiUrl), enabled == null || enabled);
            return newId;
        }
        String extra = (chatEncrypted != null ? ",chat_api_key_encrypted=:ck" : "")
                + (vectorEncrypted != null ? ",vector_api_key_encrypted=:vk" : "");
        var q = jdbc.sql("UPDATE ai_model_config SET name=:n,provider=:p,chat_api_url=:cu,chat_model=:cm,"
                        + "temperature=:t,max_tokens=:mt,vector_base_url=:vu,vector_api_path=:vp,"
                        + "embedding_model=:em,embedding_dimensions=:d,vector_concurrency=:vc,"
                        + "enabled=:on,updated_at=now()" + extra + " WHERE id=:id")
                .param("n", name).param("p", provider).param("cu", cleanUrl(chatApiUrl))
                .param("cm", chatModel).param("t", temperature).param("mt", maxTokens)
                .param("vu", cleanUrl(vectorBaseUrl)).param("vp", cleanPath(vectorApiPath))
                .param("em", embeddingModel).param("d", dimensions).param("vc", concurrency)
                .param("on", enabled == null || enabled).param("id", id);
        if (chatEncrypted != null) {
            q.param("ck", chatEncrypted);
        }
        if (vectorEncrypted != null) {
            q.param("vk", vectorEncrypted);
        }
        q.update();
        log.info("修改模型配置 id={} name={} provider={} chatModel={} chatApiUrl={} enabled={} chatKeyUpdated={} vectorKeyUpdated={}",
                id, name, provider, chatModel, cleanUrl(chatApiUrl), enabled == null || enabled,
                chatEncrypted != null, vectorEncrypted != null);
        return id;
    }

    /**
     * 删除配置，启用中的配置禁止删除。
     */
    public void delete(long id) {
        if (jdbc.sql("SELECT enabled FROM ai_model_config WHERE id=:id").param("id", id)
                .query(Boolean.class).optional().orElse(false)) {
            throw new IllegalArgumentException("当前启用的配置不能删除");
        }
        jdbc.sql("DELETE FROM ai_model_config WHERE id=:id").param("id", id).update();
        log.info("删除模型配置 id={}", id);
    }

    /**
     * 将数据库行映射为 Config 记录对象。
     */
    private Config map(Map<String, Object> r, String ck, String vk) {
        return new Config(
                ((Number) r.get("id")).longValue(),
                (String) r.get("name"),
                (String) r.get("provider"),
                (String) r.get("chat_api_url"),
                ck,
                (String) r.get("chat_model"),
                ((BigDecimal) r.get("temperature")).doubleValue(),
                ((Number) r.get("max_tokens")).intValue(),
                (String) r.get("vector_base_url"),
                (String) r.get("vector_api_path"),
                vk,
                (String) r.get("embedding_model"),
                ((Number) r.get("embedding_dimensions")).intValue(),
                ((Number) r.get("vector_concurrency")).intValue(),
                (Boolean) r.get("enabled"));
    }

    /** 判断输入是否为需要保存的新密钥（排除空值与前端掩码）。 */
    private boolean isNewKey(String s) {
        return s != null && !s.isBlank() && !s.contains("****");
    }

    /** 去除 URL 末尾的斜杠。 */
    private String cleanUrl(String s) {
        return s == null ? "" : s.replaceAll("/$", "");
    }

    /** 规范化向量接口路径，默认 /v1/embeddings 且保证以斜杠开头。 */
    private String cleanPath(String s) {
        return s == null || s.isBlank() ? "/v1/embeddings" : (s.startsWith("/") ? s : "/" + s);
    }

}
