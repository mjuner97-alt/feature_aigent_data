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
package com.agentscopea2a.mapper.ck;

import com.agentscopea2a.v2.trace.model.TraceConversation;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;
import com.agentscopea2a.v2.trace.model.TraceFilter;

/** ClickHouse Trace 表查询与批量写入 Mapper */
@Mapper
public interface TraceCkMapper {

    /** 批量插入会话汇总。 */
    void insertConversation(@Param("list") List<TraceConversation> list);

    /**
     * 批量插入 trace 事件。参数为 (eventId, conversationId, traceId, eventType,
     * eventName, source, timestamp, durationMs, eventJson) 的扁平列表，
     * 避免使用 typeHandler 处理嵌套结构。XML 中用 List<Map> 接收。
     */
    void insertEvents(@Param("list") List<java.util.Map<String, Object>> list);

    /** 按 f 筛选，跳过 offset 条，返回最多 limit 个会话的最新匹配轮次。 */
    List<TraceConversation> listConversations(@Param("f") TraceFilter filter,
                                              @Param("offset") int offset, @Param("limit") int limit);

    /** 返回符合 f 条件的独立会话数量。 */
    long countConversations(@Param("f") TraceFilter filter);

    /** 按 f 筛选，从上一批末行 after（首批为空）之后返回最多 limit 条问答轮次。 */
    List<TraceConversation> exportRounds(@Param("f") TraceFilter filter,
                                         @Param("after") TraceConversation after, @Param("limit") int limit);

    /** 按 rounds 的会话和轮次组合批量返回问答事件，firstDay、lastDay 限制扫描的日期分区。 */
    List<Map<String, String>> exportEvents(@Param("rounds") List<TraceConversation> rounds,
                                           @Param("firstDay") String firstDay, @Param("lastDay") String lastDay);

    /** 根据 conversationId 查询单个会话（取最新一轮）。 */
    TraceConversation getConversation(@Param("conversationId") String conversationId);

    /** 查询指定会话全部轮次的事件 JSON 列表（按 timestamp ASC）。 */
    List<String> listEventJsons(@Param("conversationId") String conversationId);
}
