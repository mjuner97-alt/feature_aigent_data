package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.v2.security.StoragePaths;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** 配套 PDF 的校验、整页渲染及内容寻址缓存，不承担 PPT 内容识别。调用方控制转换并发及访问权限。 */
final class PptPdfPreview {
    private static final long MAX_BYTES = 50L * 1024 * 1024;
    private static final int MAX_PAGES = 500;
    private static final int MAX_EDGE = 2400;
    private static final int MAX_CACHED_SOURCES = 256;

    // 调用方使用同一个预览信号量串行执行读取和替换。
    private final Map<Path, CachedSource> cachedSources = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, CachedSource> eldest) {
            return size() > MAX_CACHED_SOURCES;
        }
    };

    /** 校验 PDF 作为材料预览来源时的文件约束。 */
    byte[] validate(MultipartFile file, int expectedPages) {
        String name = file == null ? null : file.getOriginalFilename();
        if (file == null || file.isEmpty() || !StoragePaths.validName(name)
                || !name.toLowerCase(Locale.ROOT).endsWith(".pdf"))
            throw badRequest("请选择非空的 .pdf 预览文件");
        if (file.getSize() > MAX_BYTES) throw badRequest("预览 PDF 不能超过 50 MB");
        try {
            byte[] bytes = file.getBytes();
            if (bytes.length > MAX_BYTES) throw badRequest("预览 PDF 不能超过 50 MB");
            try (var document = open(bytes)) {
                int pages = document.getNumberOfPages();
                if (pages < 1 || pages > MAX_PAGES) throw badRequest("预览 PDF 页数须为 1 至 500 页");
                if (pages != expectedPages) throw badRequest("PDF 页数（" + pages + "）与 PPT 页数（"
                        + expectedPages + "）不一致，请上传同一份 PPT 导出的完整 PDF");
            }
            return bytes;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法读取预览 PDF，请确认文件完整且未加密", e);
        }
    }

    /** 根据当前报告或预览范围渲染展示内容。 */
    BufferedImage render(byte[] bytes, int pageNo) throws IOException {
        try (var document = open(bytes)) {
            if (pageNo < 1 || pageNo > document.getNumberOfPages())
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PDF 页面不存在");
            var box = document.getPage(pageNo - 1).getCropBox();
            float edge = Math.max(box.getWidth(), box.getHeight());
            if (!Float.isFinite(edge) || edge <= 0) throw badRequest("PDF 页面尺寸无效");
            var renderer = new PDFRenderer(document);
            renderer.setSubsamplingAllowed(true);
            return renderer.renderImage(pageNo - 1, MAX_EDGE / edge, ImageType.RGB);
        }
    }

    /** 将指定 PDF 页面转换为 PNG 预览。 */
    byte[] renderPng(byte[] bytes, int pageNo) throws IOException {
        var output = new ByteArrayOutputStream();
        if (!ImageIO.write(render(bytes, pageNo), "png", output)) throw new IOException("PNG encoder unavailable");
        return output.toByteArray();
    }

    /** 计算指定版本的 PDF 预览源文件路径。 */
    Path pdfPath(Path originalPpt) {
        // 使用原件的随机文件名关联，避免版本事务回滚后复用版本号时读到旧 PDF。
        return originalPpt.resolveSibling(originalPpt.getFileName() + ".preview.pdf");
    }

    /** 落库经校验的配置数据。 */
    void save(Path originalPpt, byte[] bytes) throws IOException {
        Path source = pdfPath(originalPpt);
        writeAtomic(source, bytes);
        cachedSources.remove(source);
    }

    /** 读取与当前 PDF 源文件匹配的已缓存预览。 */
    Path cachedPreview(Path originalPpt, int pageNo) throws IOException {
        Path source = pdfPath(originalPpt);
        if (!Files.isRegularFile(source)) return null;
        BasicFileAttributes attributes = Files.readAttributes(source, BasicFileAttributes.class);
        CachedSource cached = cachedSources.get(source);
        if (cached != null && cached.matches(attributes)) {
            Path target = previewPath(originalPpt, cached.hash(), pageNo);
            if (Files.isRegularFile(target)) return target;
        }

        byte[] bytes = Files.readAllBytes(source);
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        Path target = previewPath(originalPpt, hash, pageNo);
        if (!Files.isRegularFile(target)) writeAtomic(target, renderPng(bytes, pageNo));
        cachedSources.put(source, new CachedSource(attributes, hash));
        return target;
    }

    /** 计算指定 PDF 页面生成的预览图片路径。 */
    private Path previewPath(Path originalPpt, String hash, int pageNo) {
        return originalPpt.getParent().resolve("pdf-previews-v1").resolve(hash).resolve(pageNo + ".png");
    }

    private record CachedSource(BasicFileAttributes attributes, String hash) {
        boolean matches(BasicFileAttributes current) {
            return attributes.size() == current.size()
                    && attributes.lastModifiedTime().equals(current.lastModifiedTime())
                    && attributes.creationTime().equals(current.creationTime())
                    && Objects.equals(attributes.fileKey(), current.fileKey());
        }
    }

    /** 打开当前版本上传的 PDF 预览文件。 */
    private static PDDocument open(byte[] bytes) throws IOException {
        PDDocument document = Loader.loadPDF(bytes);
        if (document.isEncrypted()) {
            document.close();
            throw badRequest("不支持加密 PDF，请导出未加密的 PDF 后上传");
        }
        return document;
    }

    /** 先写临时文件再替换目标，避免读到不完整预览。 */
    private static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), "pdf-preview-", ".tmp");
        try {
            Files.write(temp, bytes);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** 以客户端可识别的请求错误返回预览校验信息。 */
    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
