package com.agentscopea2a.v2.pptanomaly;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;

final class UploadChecks {
    private static final long MAX_SCREENSHOT_PIXELS = 16_000_000L;
    private static final String PRESENTATION =
            "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml";

    private UploadChecks() {}

    // Read only the package metadata before publishing the version. Full slide parsing happens later.
    static void presentation(Path path) {
        try (var pkg = OPCPackage.open(path.toFile(), PackageAccess.READ)) {
            if (pkg.getPartsByContentType(PRESENTATION).size() == 1) return;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法读取 PPTX 文件", e);
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择有效的 PPTX 文件");
    }

    static String screenshot(byte[] bytes) {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (readers.hasNext()) {
                var reader = readers.next();
                try {
                    String format = reader.getFormatName();
                    if ("PNG".equalsIgnoreCase(format) || "JPEG".equalsIgnoreCase(format)) {
                        reader.setInput(input, true, true);
                        if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_SCREENSHOT_PIXELS) {
                            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "截图不能超过 1600 万像素");
                        }
                        reader.read(0);
                        return "PNG".equalsIgnoreCase(format) ? ".png" : ".jpg";
                    }
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法读取截图", e);
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "截图须为 PNG 或 JPEG");
    }
}
