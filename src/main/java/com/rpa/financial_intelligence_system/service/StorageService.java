package com.rpa.financial_intelligence_system.service;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.FileNotFoundException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 文件存储服务：支持本地磁盘与 MinIO/S3 两种存储方式，负责上传、下载、删除及配置管理。
 */
@Service
public class StorageService {

    private static final Logger log = LoggerFactory.getLogger(StorageService.class);

    /**
     * 存储配置（MinIO 密钥已解密）。
     */
    public record Config(long id, String type, String localPath, String endpoint, String accessKey,
                         String secretKey, String bucket, String region) {
    }

    private final JdbcClient jdbc;
    private final SecretCryptoService crypto;
    private final Path projectRoot;

    public StorageService(JdbcClient jdbc, SecretCryptoService crypto, @Value("${user.dir}") String root) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.projectRoot = Path.of(root).toAbsolutePath().normalize();
    }

    /**
     * 读取当前生效的存储配置。
     */
    public Config active() {
        var r = jdbc.sql("SELECT * FROM sys_storage_config ORDER BY id LIMIT 1").query().singleRow();
        return new Config(
                ((Number) r.get("id")).longValue(),
                (String) r.get("storage_type"),
                (String) r.get("local_path"),
                (String) r.get("minio_endpoint"),
                (String) r.get("minio_access_key"),
                crypto.decrypt((String) r.get("minio_secret_key_encrypted")),
                (String) r.get("minio_bucket"),
                (String) r.get("minio_region"));
    }

    /**
     * 返回给前端的存储设置（不暴露明文密钥）。
     */
    public Map<String, Object> settings() {
        var c = active();
        var m = new LinkedHashMap<String, Object>();
        m.put("id", c.id());
        m.put("storageType", c.type());
        m.put("localPath", c.localPath());
        m.put("minioEndpoint", c.endpoint());
        m.put("minioAccessKey", c.accessKey());
        m.put("hasMinioSecret", c.secretKey() != null && !c.secretKey().isBlank());
        m.put("minioBucket", c.bucket());
        m.put("minioRegion", c.region());
        return m;
    }

    /**
     * 保存存储设置；密钥为掩码或空值时保持原值不变。
     */
    @Transactional
    public void save(String type, String localPath, String endpoint, String accessKey, String secret,
                     String bucket, String region, long userId) {
        String encrypted = secret != null && !secret.isBlank() && !secret.contains("*")
                ? crypto.encrypt(secret) : null;
        var sql = "UPDATE sys_storage_config SET storage_type=:t,local_path=:l,minio_endpoint=:e,"
                + "minio_access_key=:a,minio_bucket=:b,minio_region=:r,updated_by=:u,updated_at=now()"
                + (encrypted == null ? "" : ",minio_secret_key_encrypted=:s")
                + " WHERE id=(SELECT id FROM sys_storage_config ORDER BY id LIMIT 1)";
        var q = jdbc.sql(sql)
                .param("t", type)
                .param("l", localPath == null || localPath.isBlank() ? "data/uploads" : localPath)
                .param("e", endpoint)
                .param("a", accessKey)
                .param("b", bucket)
                .param("r", region)
                .param("u", userId);
        if (encrypted != null) {
            q.param("s", encrypted);
        }
        q.update();
        log.info("保存存储配置 type={} localPath={} minioEndpoint={} bucket={} userId={} 密钥已更新={}",
                type, localPath, endpoint, bucket, userId, encrypted != null);
    }

    /**
     * 测试当前存储连接：本地检查目录可写，MinIO 检查/创建 Bucket。
     */
    public Map<String, Object> test() {
        var c = active();
        log.info("开始测试存储连接 type={} localPath={} minioEndpoint={} bucket={}",
                c.type(), c.localPath(), c.endpoint(), c.bucket());
        try {
            if (c.type().equals("LOCAL")) {
                Path p = localRoot(c);
                Files.createDirectories(p);
                if (!Files.isWritable(p)) {
                    throw new IllegalStateException("目录不可写");
                }
                log.info("存储连接测试成功 type=LOCAL path={}", p);
                return Map.of("success", true, "type", "LOCAL", "path", p.toString());
            }
            var client = minio(c);
            boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(c.bucket()).build());
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(c.bucket())
                        .region(blank(c.region()) ? null : c.region()).build());
            }
            log.info("存储连接测试成功 type=MINIO bucket={} bucketCreated={}", c.bucket(), !exists);
            return Map.of("success", true, "type", "MINIO", "bucket", c.bucket());
        } catch (Exception e) {
            log.error("存储连接测试失败 type={} endpoint={} bucket={}: {}",
                    c.type(), c.endpoint(), c.bucket(), e.getMessage(), e);
            throw new IllegalArgumentException("存储连接失败：" + e.getMessage());
        }
    }

    /**
     * 上传文件：先按“日期/UUID_原文件名”生成对象键并写入存储，再登记 sys_file 表。
     */
    public Map<String, Object> upload(MultipartFile file, long userId) throws Exception {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("文件不能为空");
        }
        var c = active();
        // 清理文件名中的非法字符，避免路径穿越
        String safe = Optional.ofNullable(file.getOriginalFilename()).orElse("file")
                .replaceAll("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]", "_");
        String name = LocalDate.now() + "/" + UUID.randomUUID() + "_" + safe;
        String objectKey;
        String bucket = null;
        if (c.type().equals("LOCAL")) {
            Path root = localRoot(c);
            Path target = root.resolve(name).normalize();
            if (!target.startsWith(root)) {
                throw new IllegalArgumentException("非法文件路径");
            }
            Files.createDirectories(target.getParent());
            file.transferTo(target);
            objectKey = projectRoot.relativize(target).toString();
        } else {
            var client = minio(c);
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(c.bucket()).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(c.bucket()).build());
            }
            try (InputStream in = file.getInputStream()) {
                client.putObject(PutObjectArgs.builder().bucket(c.bucket()).object(name)
                        .stream(in, file.getSize(), -1).contentType(file.getContentType()).build());
            }
            objectKey = name;
            bucket = c.bucket();
        }
        long id = jdbc.sql("INSERT INTO sys_file(original_name,object_key,storage_type,bucket,content_type,"
                        + "size_bytes,uploader_id) VALUES(:n,:k,:t,:b,:c,:s,:u) RETURNING id")
                .param("n", safe).param("k", objectKey).param("t", c.type()).param("b", bucket)
                .param("c", file.getContentType()).param("s", file.getSize()).param("u", userId)
                .query(Long.class).single();
        log.info("文件上传成功 fileId={} type={} name={} size={} userId={} objectKey={}",
                id, c.type(), safe, file.getSize(), userId, objectKey);
        return Map.of("id", id, "name", safe, "size", file.getSize());
    }

    /**
     * 根据文件记录读取文件资源。
     */
    public Resource download(Map<String, Object> f) throws Exception {
        if ("LOCAL".equals(f.get("storage_type"))) {
            Path p = projectRoot.resolve((String) f.get("object_key")).normalize();
            if (!p.startsWith(projectRoot) || !Files.exists(p)) {
                log.warn("本地文件不存在或路径非法 fileId={} objectKey={}", f.get("id"), f.get("object_key"));
                throw new FileNotFoundException("文件不存在");
            }
            return new FileSystemResource(p);
        }
        var c = active();
        InputStream in = minio(c).getObject(GetObjectArgs.builder()
                .bucket((String) f.get("bucket")).object((String) f.get("object_key")).build());
        return new InputStreamResource(in);
    }

    /**
     * 删除物理文件并将数据库记录标记为 DELETED。
     */
    public void delete(Map<String, Object> f) throws Exception {
        if ("LOCAL".equals(f.get("storage_type"))) {
            Files.deleteIfExists(projectRoot.resolve((String) f.get("object_key")).normalize());
        } else {
            var c = active();
            minio(c).removeObject(RemoveObjectArgs.builder()
                    .bucket((String) f.get("bucket")).object((String) f.get("object_key")).build());
        }
        jdbc.sql("UPDATE sys_file SET status='DELETED',updated_at=now() WHERE id=:id")
                .param("id", f.get("id")).update();
        log.info("删除文件成功 fileId={} name={} storageType={}",
                f.get("id"), f.get("original_name"), f.get("storage_type"));
    }

    /** 解析本地存储根目录（支持绝对路径与相对项目根目录的路径）。 */
    private Path localRoot(Config c) {
        Path p = Path.of(c.localPath());
        return (p.isAbsolute() ? p : projectRoot.resolve(p)).normalize();
    }

    /** 根据配置构建 MinIO 客户端并校验必要参数。 */
    private MinioClient minio(Config c) {
        if (blank(c.endpoint()) || blank(c.accessKey()) || blank(c.secretKey()) || blank(c.bucket())) {
            throw new IllegalArgumentException("MinIO 配置不完整");
        }
        return MinioClient.builder()
                .endpoint(c.endpoint())
                .credentials(c.accessKey(), c.secretKey())
                .build();
    }

    /** 判断字符串是否为空白。 */
    private boolean blank(String s) {
        return s == null || s.isBlank();
    }

}
