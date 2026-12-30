/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.agentscopea2a.v2.trace.service;

import com.agentscopea2a.mapper.ck.TraceCkMapper;
import com.agentscopea2a.v2.trace.model.TraceConversation;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import com.agentscopea2a.v2.trace.model.TraceFilter;
import java.util.HashMap;
import com.agentscopea2a.v2.auth.mapper.DeveloperPlPersonInfoMapper;
import org.springframework.dao.DataAccessException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Trace 查询服务，提供会话列表和单会话详情查询 */
@lombok.extern.slf4j.Slf4j
@Service
public class TraceQueryService {

    private final TraceCkMapper traceCkMapper;

    private final DeveloperPlPersonInfoMapper people;

    /** 注入会话查询接口 traceCkMapper 和提问人台账 people。 */
    public TraceQueryService(TraceCkMapper traceCkMapper, DeveloperPlPersonInfoMapper people) {
        this.people = people;
        this.traceCkMapper = traceCkMapper;
    }

    /** 以 filter 筛选，返回从第 page 页（零起）开始的会话和总数，每页 size 上限 100。 */
    public Map<String, Object> listConversations(TraceFilter filter, int page, int size) {
        size = Math.max(1, Math.min(size, 100));
        page = Math.max(0, Math.min(page, Integer.MAX_VALUE / size));
        List<TraceConversation> rows = traceCkMapper.listConversations(filter, page * size, size);
        if (rows == null) rows = List.of();
        Map<String, String> names = new HashMap<>();
        try {
            TraceUserNames.load(people, rows, names);
        } catch (DataAccessException e) {
            // 人员台账不可用时仍可查看 CK 会话，前端退回展示原始账号。
            log.warn("会话提问人姓名查询失败，改为显示账号", e);
        }
        List<Map<String, Object>> items = rows.stream().map(row -> {
            var item = toSummary(row);
            item.put("userName", names.getOrDefault(row.getUserId(), ""));
            return item;
        }).toList();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("conversations", items);
        resp.put("total", traceCkMapper.countConversations(filter));
        resp.put("page", page);
        resp.put("size", size);
        return resp;
    }

    /** 单会话详情（含全部轮次的事件 JSON 列表，按 timestamp ASC）。 */
    public Map<String, Object> getDetail(String conversationId) {
        TraceConversation c = traceCkMapper.getConversation(conversationId);
        if (c == null) return null;
        List<String> events = traceCkMapper.listEventJsons(conversationId);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("conversation", toSummary(c));
        resp.put("events", events == null ? List.of() : events);
        return resp;
    }

    // -------- helpers --------

    private static Map<String, Object> toSummary(TraceConversation c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("conversationId", nv(c.getConversationId()));
        m.put("traceId", nv(c.getTraceId()));
        m.put("userId", nv(c.getUserId()));
        m.put("environment", nv(c.getEnvironment()));
        m.put("source", nv(c.getSource()));
        m.put("agentId", nv(c.getAgentId()));
        m.put("agentName", nv(c.getAgentName()));
        m.put("startTime", toIso(c.getStartTs()));
        m.put("endTime", toIso(c.getEndTs()));
        m.put("durationMs", c.getDurationMs());
        m.put("status", nv(c.getStatus()));
        m.put("errorMessage", nv(c.getErrorMessage()));
        m.put("eventCount", c.getEventCount());
        m.put("tokenInput", c.getTokenInput());
        m.put("tokenOutput", c.getTokenOutput());
        m.put("model", nv(c.getModel()));
        return m;
    }

    private static String nv(String s) { return s == null ? "" : s; }

    private static String toIso(Timestamp ts) {
        if (ts == null) return "";
        return ts.toInstant().toString();
    }
}
