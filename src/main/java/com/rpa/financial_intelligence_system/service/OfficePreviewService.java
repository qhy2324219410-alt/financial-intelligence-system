package com.rpa.financial_intelligence_system.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Office 文档在线预览服务：调用 LibreOffice 将文档转换为 PDF 并按文件缓存。
 */
@Service
public class OfficePreviewService {

    private static final Logger log = LoggerFactory.getLogger(OfficePreviewService.class);

    /** 支持转换为 PDF 的 Office 扩展名。 */
    private static final Set<String> SUPPORTED = Set.of("doc", "docx", "xls", "xlsx", "xlsm", "ppt", "pptx");

    private final StorageService storage;
    private final String command;
    private final Duration timeout;
    private final Path cacheRoot;
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();

    public OfficePreviewService(StorageService storage,
                                @Value("${app.preview.libreoffice-command:soffice}") String command,
                                @Value("${app.preview.timeout-seconds:60}") long timeoutSeconds) throws Exception {
        this.storage = storage;
        this.command = command;
        this.timeout = Duration.ofSeconds(Math.max(10, timeoutSeconds));
        this.cacheRoot = Path.of(System.getProperty("java.io.tmpdir"), "finsight-office-preview")
                .toAbsolutePath().normalize();
        Files.createDirectories(cacheRoot);
    }

    /**
     * 获取文件对应的 PDF 资源，命中缓存时直接返回，否则调用 LibreOffice 转换。
     */
    public ByteArrayResource pdf(Map<String, Object> file) throws Exception {
        String name = String.valueOf(file.get("original_name"));
        String ext = extension(name);
        if (!SUPPORTED.contains(ext)) {
            throw new IllegalArgumentException("该文件不是可转换的 Office 文档");
        }
        long id = ((Number) file.get("id")).longValue();
        long size = ((Number) file.get("size_bytes")).longValue();
        Path cached = cacheRoot.resolve(id + "-" + size + ".pdf");
        if (Files.exists(cached) && Files.size(cached) > 0) {
            log.debug("Office 预览命中缓存 fileId={} name={}", id, name);
            return new ByteArrayResource(Files.readAllBytes(cached));
        }
        // 同一文件并发转换时串行化，避免重复启动 LibreOffice 进程
        Object lock = locks.computeIfAbsent(id, key -> new Object());
        try {
            synchronized (lock) {
                if (Files.exists(cached) && Files.size(cached) > 0) {
                    log.debug("Office 预览等待转换后命中缓存 fileId={} name={}", id, name);
                    return new ByteArrayResource(Files.readAllBytes(cached));
                }
                return convert(file, name, ext, cached);
            }
        } finally {
            locks.remove(id, lock);
        }
    }

    /**
     * 判断文件类型是否支持 Office 转换。
     */
    public boolean supports(String name) {
        return SUPPORTED.contains(extension(name));
    }

    /**
     * 清除指定文件的预览缓存。
     */
    public void evict(long id) {
        try (var paths = Files.list(cacheRoot)) {
            paths.filter(path -> path.getFileName().toString().startsWith(id + "-"))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (Exception e) {
                            log.debug("删除 Office 预览缓存文件失败 path={}: {}", path, e.getMessage());
                        }
                    });
        } catch (Exception e) {
            log.warn("清理 Office 预览缓存失败 fileId={}: {}", id, e.getMessage());
        }
    }

    /**
     * 在临时目录中执行 LibreOffice 无头转换，成功后写入缓存并返回 PDF 字节。
     */
    private ByteArrayResource convert(Map<String, Object> file, String originalName, String ext,
                                      Path cached) throws Exception {
        long start = System.currentTimeMillis();
        log.info("开始调用 LibreOffice 转换文档 fileId={} name={} command={}",
                file.get("id"), originalName, command);
        Path work = Files.createTempDirectory(cacheRoot, "job-");
        String base = "document";
        Path input = work.resolve(base + "." + ext);
        Path logFile = work.resolve("convert.log");
        try (InputStream in = storage.download(file).getInputStream()) {
            Files.copy(in, input, StandardCopyOption.REPLACE_EXISTING);
        }
        Process process;
        // 使用隔离的用户配置目录，避免并发实例争用同一 LibreOffice 配置锁
        String isolatedProfile = "-env:UserInstallation=" + work.resolve("profile").toUri();
        try {
            process = new ProcessBuilder(command, isolatedProfile, "--headless", "--nologo",
                    "--nodefault", "--nofirststartwizard", "--norestore", "--convert-to", "pdf",
                    "--outdir", work.toString(), input.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(logFile.toFile())
                    .start();
        } catch (Exception e) {
            log.error("启动 LibreOffice 转换进程失败 fileId={} command={}: {}",
                    file.get("id"), command, e.getMessage(), e);
            deleteTree(work);
            throw new IllegalArgumentException("Office 预览服务未安装或未配置，请安装 LibreOffice 后重试");
        }
        boolean finished = process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            deleteTree(work);
            log.error("LibreOffice 转换超时 fileId={} name={} timeout={}s",
                    file.get("id"), originalName, timeout.toSeconds());
            throw new IllegalArgumentException("Office 文件转换超时，请下载后查看");
        }
        Path output = work.resolve(base + ".pdf");
        if (process.exitValue() != 0 || !Files.exists(output) || Files.size(output) == 0) {
            String detail = Files.exists(logFile) ? Files.readString(logFile) : "";
            log.error("LibreOffice 转换失败 fileId={} name={} exitCode={} detail={}",
                    file.get("id"), originalName, process.exitValue(), detail.isBlank() ? "-" : detail.trim());
            deleteTree(work);
            throw new IllegalArgumentException("Office 文件转换失败"
                    + (detail.isBlank() ? "" : "：" + detail.lines().findFirst().orElse("")));
        }
        Files.move(output, cached, StandardCopyOption.REPLACE_EXISTING);
        byte[] bytes = Files.readAllBytes(cached);
        deleteTree(work);
        log.info("LibreOffice 转换完成 fileId={} name={} size={}B cost={}ms",
                file.get("id"), originalName, bytes.length, System.currentTimeMillis() - start);
        return new ByteArrayResource(bytes);
    }

    /** 提取文件名扩展名并转为小写。 */
    private String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 递归删除临时工作目录。 */
    private void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            paths.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception e) {
                    log.debug("删除 LibreOffice 临时文件失败 path={}: {}", path, e.getMessage());
                }
            });
        } catch (Exception e) {
            log.debug("清理 LibreOffice 临时目录失败 root={}: {}", root, e.getMessage());
        }
    }

}
