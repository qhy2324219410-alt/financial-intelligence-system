package com.rpa.financial_intelligence_system.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** 企业文档文本抽取器。分页文档保留页码，表格文档转换为 Markdown 表格。 */
@Service
public class KnowledgeParserService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeParserService.class);

    /**
     * 解析后的单页/单表文本。
     *
     * @param pageNumber 页码或工作表序号（从 1 开始）
     * @param text       规范化后的文本
     */
    public record ParsedPage(Integer pageNumber, String text) {
    }

    private final StorageService storage;

    public KnowledgeParserService(StorageService storage) {
        this.storage = storage;
    }

    /**
     * 根据文件扩展名选择解析器，抽取出分页文本。
     */
    public List<ParsedPage> parse(Map<String, Object> file) throws Exception {
        long start = System.currentTimeMillis();
        String name = String.valueOf(file.get("original_name"));
        String extension = extension(name);
        log.info("开始解析知识库文档 fileId={} name={} extension={}", file.get("id"), name, extension);
        Resource resource = storage.download(file);
        try (InputStream input = resource.getInputStream()) {
            List<ParsedPage> pages = switch (extension) {
                case "pdf" -> parsePdf(input);
                case "docx" -> parseDocx(input);
                case "doc" -> parseDoc(input);
                case "xlsx", "xls", "xlsm" -> parseExcel(input);
                case "md", "markdown", "txt", "csv", "json", "xml", "html" ->
                        List.of(new ParsedPage(1, new String(input.readAllBytes(), StandardCharsets.UTF_8)));
                default -> {
                    log.warn("暂不支持解析该文档类型 fileId={} name={} extension={}", file.get("id"), name, extension);
                    throw new IllegalArgumentException("暂不支持将 ." + extension + " 文件解析为知识库文档");
                }
            };
            log.info("知识库文档解析完成 fileId={} 页数={} cost={}ms",
                    file.get("id"), pages.size(), System.currentTimeMillis() - start);
            return pages;
        }
    }

    /**
     * 逐页提取 PDF 文本，跳过空白页。
     */
    private List<ParsedPage> parsePdf(InputStream input) throws Exception {
        try (var document = Loader.loadPDF(input.readAllBytes())) {
            var pages = new ArrayList<ParsedPage>();
            var stripper = new PDFTextStripper();
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = normalize(stripper.getText(document));
                if (!text.isBlank()) {
                    pages.add(new ParsedPage(page, text));
                }
            }
            return pages;
        }
    }

    /**
     * 提取 DOCX 段落与表格（表格转为 Markdown）。
     */
    private List<ParsedPage> parseDocx(InputStream input) throws Exception {
        try (var document = new XWPFDocument(input)) {
            var blocks = new ArrayList<String>();
            document.getParagraphs().forEach(p -> {
                if (!p.getText().isBlank()) {
                    blocks.add(p.getText());
                }
            });
            for (XWPFTable table : document.getTables()) {
                blocks.add(tableMarkdown(table));
            }
            return List.of(new ParsedPage(1, normalize(String.join("\n\n", blocks))));
        }
    }

    /**
     * 提取旧版 Word(.doc) 文本。
     */
    private List<ParsedPage> parseDoc(InputStream input) throws Exception {
        try (var extractor = new WordExtractor(input)) {
            return List.of(new ParsedPage(1, normalize(extractor.getText())));
        }
    }

    /**
     * 提取 Excel 每个工作表为 Markdown 表格，工作表序号作为页码。
     */
    private List<ParsedPage> parseExcel(InputStream input) throws Exception {
        try (Workbook workbook = WorkbookFactory.create(input)) {
            var pages = new ArrayList<ParsedPage>();
            var formatter = new DataFormatter();
            for (int sheetIndex = 0; sheetIndex < workbook.getNumberOfSheets(); sheetIndex++) {
                Sheet sheet = workbook.getSheetAt(sheetIndex);
                int maxColumns = 0;
                for (Row row : sheet) {
                    maxColumns = Math.max(maxColumns, row.getLastCellNum());
                }
                if (maxColumns <= 0) {
                    continue;
                }
                var markdown = new StringBuilder("## ").append(sheet.getSheetName()).append("\n\n");
                int rowIndex = 0;
                for (Row row : sheet) {
                    markdown.append('|');
                    for (int column = 0; column < maxColumns; column++) {
                        Cell cell = row.getCell(column);
                        String value = formatter.formatCellValue(cell)
                                .replace("|", "\\|").replace("\n", " ");
                        markdown.append(' ').append(value).append(" |");
                    }
                    markdown.append('\n');
                    // 首行后追加 Markdown 表格分隔行
                    if (rowIndex++ == 0) {
                        markdown.append('|');
                        for (int column = 0; column < maxColumns; column++) {
                            markdown.append(" --- |");
                        }
                        markdown.append('\n');
                    }
                }
                String text = normalize(markdown.toString());
                if (!text.isBlank()) {
                    pages.add(new ParsedPage(sheetIndex + 1, text));
                }
            }
            return pages;
        }
    }

    /**
     * 将 XWPFTable 转换为 Markdown 表格文本。
     */
    private String tableMarkdown(XWPFTable table) {
        var out = new StringBuilder();
        int columns = table.getRows().stream()
                .mapToInt(row -> row.getTableCells().size()).max().orElse(0);
        for (int rowIndex = 0; rowIndex < table.getRows().size(); rowIndex++) {
            var row = table.getRows().get(rowIndex);
            out.append('|');
            for (int column = 0; column < columns; column++) {
                String value = column < row.getTableCells().size()
                        ? row.getCell(column).getText() : "";
                out.append(' ').append(value.replace("|", "\\|").replace("\n", " ")).append(" |");
            }
            out.append('\n');
            // 首行后追加 Markdown 表格分隔行
            if (rowIndex == 0) {
                out.append('|');
                for (int column = 0; column < columns; column++) {
                    out.append(" --- |");
                }
                out.append('\n');
            }
        }
        return out.toString();
    }

    /**
     * 清理空字符、压缩多余空白并合并连续空行。
     */
    private String normalize(String text) {
        return Optional.ofNullable(text).orElse("")
                .replace('\u0000', ' ')
                .replaceAll("[ \\t]+", " ")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }

    /** 提取小写扩展名（不含点），无扩展名返回空串。 */
    private String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

}
