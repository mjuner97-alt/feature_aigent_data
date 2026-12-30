package com.agentscopea2a.v2.pptanomaly;

import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.util.HtmlUtils;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.util.Base64;
import java.util.Locale;

/** 随材料版本保存并显示在通知正文中的补充信息。 */
public record PptNotificationExtras(String newsUrl, String detailUrl, String contactImageDataUrl) {
    private static final int MAX_IMAGE_BYTES = 512 * 1024;
    private static final long MAX_IMAGE_PIXELS = 4_000_000;

    /** 材料类型的通知选项；位掩码中已有的位同时用于读取历史配置。 */
    public record Fields(boolean feedbackAddress, boolean newsAddress, boolean detailAddress, boolean materialContact,
                         boolean supervisorReport) {
        static final Fields NONE = new Fields(false, false, false, false);
        private static final int FEEDBACK = 1;
        private static final int NEWS = 2;
        private static final int DETAIL = 4;
        private static final int CONTACT = 8;
        private static final int SUPERVISOR_REPORT = 16;

        public Fields(boolean feedbackAddress, boolean newsAddress, boolean detailAddress, boolean materialContact) {
            this(feedbackAddress, newsAddress, detailAddress, materialContact, false);
        }

        /** 编码为材料类型配置中的通知选项位掩码。 */
        int mask() {
            return (feedbackAddress ? FEEDBACK : 0) | (newsAddress ? NEWS : 0)
                    | (detailAddress ? DETAIL : 0) | (materialContact ? CONTACT : 0)
                    | (supervisorReport ? SUPERVISOR_REPORT : 0);
        }

        /** 从数据库的位掩码还原各项独立开关。 */
        static Fields fromMask(int mask) {
            return new Fields((mask & FEEDBACK) != 0, (mask & NEWS) != 0,
                    (mask & DETAIL) != 0, (mask & CONTACT) != 0, (mask & SUPERVISOR_REPORT) != 0);
        }
    }

    /** 按材料类型开关接收上传的地址文本和联系人图片。 */
    static PptNotificationExtras fromUpload(Fields fields, String newsUrl, String detailUrl, MultipartFile contactImage) {
        String news = uploadAddress(fields.newsAddress(), newsUrl, "网讯地址");
        String details = uploadAddress(fields.detailAddress(), detailUrl, "明细地址");
        return new PptNotificationExtras(news, details, uploadImage(fields.materialContact(), contactImage));
    }

    /** 接收地址原文，只检查配置开关和数据库字段长度。 */
    private static String uploadAddress(boolean enabled, String value, String label) {
        if (value == null || value.isBlank()) return null;
        if (!enabled) throw new IllegalArgumentException("当前材料类型未启用" + label);
        String address = value.strip();
        if (address.length() > 1024) throw new IllegalArgumentException(label + "长度不能超过 1024 个字符");
        return address;
    }

    /** 校验图片格式、字节数和像素数后生成内嵌数据。 */
    private static String uploadImage(boolean enabled, MultipartFile image) {
        if (image == null) return null;
        if (!enabled) throw new IllegalArgumentException("当前材料类型未启用材料联系人");
        if (image.isEmpty()) throw new IllegalArgumentException("材料联系人图片不能为空");
        if (image.getSize() > MAX_IMAGE_BYTES) throw new IllegalArgumentException("材料联系人图片不能超过 512 KB");
        try {
            byte[] bytes = image.getBytes();
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) throw new IllegalArgumentException("材料联系人图片仅支持 PNG、JPG 和 JPEG");
                var reader = readers.next();
                try {
                    String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                    if (format.equals("jpg")) format = "jpeg";
                    if (!format.equals("png") && !format.equals("jpeg")) {
                        throw new IllegalArgumentException("材料联系人图片仅支持 PNG、JPG 和 JPEG");
                    }
                    reader.setInput(input, true, true);
                    if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_IMAGE_PIXELS) {
                        throw new IllegalArgumentException("材料联系人图片不能超过 400 万像素");
                    }
                    reader.read(0);
                    return "data:image/" + format + ";base64," + Base64.getEncoder().encodeToString(bytes);
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取材料联系人图片，请重新选择", e);
        }
    }

    /** 渲染邮件末尾已启用的补充链接和联系人图片。 */
    String html(Fields fields) {
        var html = new StringBuilder();
        if (fields.newsAddress()) appendLink(html, "网讯地址", newsUrl);
        if (fields.detailAddress()) appendLink(html, "明细地址", detailUrl);
        if (fields.materialContact() && contactImageDataUrl != null) {
            html.append("<p>材料联系人：<br><img style=\"max-width:100%;height:auto\" alt=\"材料联系人\" src=\"")
                    .append(HtmlUtils.htmlEscape(contactImageDataUrl)).append("\"></p>");
        }
        return html.toString();
    }

    /** 地址按原文展示，只将可用的 HTTP(S) 地址渲染为邮件链接。 */
    private static void appendLink(StringBuilder html, String label, String url) {
        if (url == null || url.isBlank()) return;
        String escaped = HtmlUtils.htmlEscape(url);
        html.append("<p>").append(label).append("：");
        if (isHttpLink(url)) {
            html.append("<a href=\"").append(escaped).append("\">").append(escaped).append("</a>");
        } else {
            html.append(escaped);
        }
        html.append("</p>");
    }

    /** 非 HTTP(S) 或无法解析的地址仍可作为纯文本显示。 */
    private static boolean isHttpLink(String value) {
        try {
            URI uri = URI.create(value);
            return uri.getHost() != null
                    && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
