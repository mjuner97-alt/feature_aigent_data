package com.agentscopea2a.v2.pptanomaly;

/** 规范化例会材料通知中的手填链接。 */
final class PptMaterialDetailUrls {
    /** 通知地址的字符上限，与数据库列宽保持一致。 */
    private static final int MAX_LENGTH = 1024;

    /** 保留工具类的私有构造入口。 */
    private PptMaterialDetailUrls() {}

    /**
     * 规范化用户输入的明细地址：去首尾空白，空白视为未填写返回 null，
     * 必须是 http 或 https 开头的完整地址，超长或格式不符时抛出 IllegalArgumentException。
     */
    static String normalize(String detailUrl) {
        return normalize(detailUrl, "明细地址");
    }

    /** 校验并规范化可用于通知链接的 HTTP 或 HTTPS 地址。 */
    static String normalize(String detailUrl, String label) {
        if (detailUrl == null) return null;
        String address = detailUrl.strip();
        // 空白链接统一保存为缺省值。
        if (address.isEmpty()) return null;
        if (address.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(label + "长度不能超过 " + MAX_LENGTH + " 个字符");
        }
        String lower = address.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            throw new IllegalArgumentException(label + "必须以 http:// 或 https:// 开头");
        }
        // 地址中不允许出现空白字符，避免生成无法点击的通知链接。
        if (address.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException(label + "不能包含空白字符");
        }
        java.net.URI uri;
        try {
            uri = java.net.URI.create(address);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(label + "格式无效");
        }
        if (uri.getHost() == null) throw new IllegalArgumentException(label + "必须包含有效的主机名");
        return address;
    }
}
