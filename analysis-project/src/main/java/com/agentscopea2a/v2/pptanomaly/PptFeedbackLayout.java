package com.agentscopea2a.v2.pptanomaly;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 维护反馈分栏的原显示顺序，兼容旧版分栏和无法归属个人的共享说明。 */
final class PptFeedbackLayout {
    // 格式前缀用于区分按显示顺序写入的新数据与旧版按提交顺序写入的 JSON。
    private static final String PREFIX = "ppt-feedback-layout:v1\n";
    // 共享说明使用专用键，空字符串仍表示当前未分派事项的填写栏。
    static final String SHARED = "\u0000";

    private final ObjectMapper mapper;

    PptFeedbackLayout(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** 还原历史栏位和附件引用，补齐当前经办人的填写栏。 */
    LinkedHashMap<String, String> slots(String stored, String explanation, List<String> handlers) {
        var slots = new LinkedHashMap<String, String>();
        if (stored == null) {
            if (explanation != null && !explanation.isEmpty()) slots.put(SHARED, explanation);
        } else if (stored.startsWith(PREFIX)) {
            slots.putAll(read(stored.substring(PREFIX.length())));
        } else {
            var legacy = read(stored);
            // 旧页面按经办人账号显示，旧 JSON 按提交顺序写入，先用经办名单还原显示顺序。
            for (String handler : handlers) slots.put(handler, legacy.getOrDefault(handler, ""));
            legacy.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> slots.putIfAbsent(entry.getKey(), entry.getValue()));
        }
        append(slots, handlers);
        return slots;
    }

    /** 将新增经办人的空白栏追加到末尾，既有栏位及其内容保留原位。 */
    void append(Map<String, String> slots, List<String> handlers) {
        var current = handlers.isEmpty() ? List.of("") : handlers;
        current.forEach(handler -> slots.putIfAbsent(handler, ""));
    }

    /** 仅用当前经办人的位置进行重排，按账号取回内容，避免历史说明或附件错位。 */
    Map<String, String> reorder(Map<String, String> slots, List<String> handlers) {
        append(slots, handlers);
        var active = java.util.Set.copyOf(handlers);
        var order = handlers.iterator();
        var result = new LinkedHashMap<String, String>();
        for (String key : slots.keySet()) {
            String account = active.contains(key) ? order.next() : key;
            result.put(account, slots.get(account));
        }
        return result;
    }

    /** 序列化带格式前缀的有序分栏，复用现有反馈字段。 */
    String encode(Map<String, String> slots) {
        try {
            return PREFIX + mapper.writeValueAsString(slots);
        } catch (IOException e) {
            throw new IllegalStateException("无法保存经办人反馈", e);
        }
    }

    /** 将保存的反馈版式解析成可用于恢复的结构。 */
    private LinkedHashMap<String, String> read(String json) {
        try {
            LinkedHashMap<String, String> layout = mapper.readValue(json, new TypeReference<>() {});
            if (layout == null) throw new IllegalStateException("经办人反馈分栏为 null");
            return layout;
        } catch (IOException e) {
            throw new IllegalStateException("无法读取经办人反馈", e);
        }
    }
}
