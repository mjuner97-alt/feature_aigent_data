package com.agentscopea2a.v2.pptanomaly;

import org.apache.poi.poifs.filesystem.FileMagic;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;

/** 在材料入库和读取历史原稿时识别文件容器，避免向用户暴露 POI 的 Excel 示例。 */
final class PptxReader {
    private PptxReader() {}

    /** 打开演示文稿，调用方负责关闭原始输入流和返回的文稿。 */
    static XMLSlideShow open(InputStream source) throws IOException {
        InputStream input = checkFormat(source);
        try {
            return new XMLSlideShow(input);
        } catch (IOException | RuntimeException e) {
            // ZIP 文件头也可能来自其他 Office 文件或截断的压缩包。
            throw invalidFormat(e);
        }
    }

    /** 返回从头可读的流。保存前只检查容器，避免正常上传重复构建完整的幻灯片对象。 */
    static InputStream checkFormat(InputStream source) throws IOException {
        InputStream input = FileMagic.prepareToCheckMagic(source);
        FileMagic magic = FileMagic.valueOf(input);
        if (magic == FileMagic.OOXML) return input;
        if (magic != FileMagic.OLE2) throw invalidFormat(null);

        // 旧版 PPT 和带打开密码的 OOXML 共用 OLE2 文件头，需要检查根目录流。
        String reason;
        try (var fs = new POIFSFileSystem(input)) {
            var root = fs.getRoot();
            if (root.hasEntry("EncryptionInfo") && root.hasEntry("EncryptedPackage")) {
                reason = "文件已加密，请在 PowerPoint 或 WPS 中取消打开密码，另存为 .pptx 后重新上传";
            } else if (root.hasEntry("PowerPoint Document")) {
                reason = "文件为旧版 .ppt，请用 PowerPoint 或 WPS 另存为 .pptx 后重新上传，不能只修改后缀名";
            } else {
                reason = null;
            }
        } catch (IOException | RuntimeException e) {
            throw invalidFormat(e);
        }
        if (reason == null) throw invalidFormat(null);
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    /** 对无法识别的文件保留原始异常供排查，仅向页面返回处理建议。 */
    private static ResponseStatusException invalidFormat(Exception cause) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "无法识别 PPTX，文件格式不正确或已损坏，请用 PowerPoint 或 WPS 另存为 .pptx 后重新上传", cause);
    }
}
