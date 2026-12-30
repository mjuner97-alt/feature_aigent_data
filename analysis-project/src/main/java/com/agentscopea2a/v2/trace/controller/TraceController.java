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
package com.agentscopea2a.v2.trace.controller;

import com.agentscopea2a.v2.trace.service.TraceQueryService;
import com.agentscopea2a.v2.trace.service.PreReasoningChatCompletionConverter;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.io.IOException;
import jakarta.servlet.http.HttpServletResponse;
import com.agentscopea2a.v2.trace.model.TraceFilter;
import com.agentscopea2a.v2.trace.service.TraceExportService;
import org.springframework.web.bind.annotation.ModelAttribute;

/** Trace 查询 REST 接口，提供会话列表、问答导出和单会话详情 */
@RestController
@RequestMapping("/api/trace")
@CrossOrigin(origins = "*", maxAge = 3600)
public class TraceController {

    private final TraceQueryService traceQueryService;
    private final PreReasoningChatCompletionConverter chatCompletionConverter;

    private final TraceExportService exportService;

    /** 注入查询、请求转换及问答导出服务。 */
    public TraceController(TraceExportService exportService, TraceQueryService traceQueryService,
                           PreReasoningChatCompletionConverter chatCompletionConverter) {
        this.exportService = exportService;
        this.traceQueryService = traceQueryService;
        this.chatCompletionConverter = chatCompletionConverter;
    }

    /** 按 filter 查询从零开始的 page 页，每页 size 条，返回会话摘要和总数。 */
    @GetMapping("/conversations")
    public Map<String, Object> listConversations(@ModelAttribute TraceFilter filter,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return traceQueryService.listConversations(filter, page, size);
    }

    /** 按列表条件 filter 导出到 response，scope 为我的时需指定用户，避免缺失筛选条件导致全量导出。
     * 无数据返回 204，写文件失败抛出 IOException。 */
    @GetMapping("/conversations/export")
    public void export(@ModelAttribute TraceFilter filter, @RequestParam(value = "scope", defaultValue = "mine") String scope,
                       HttpServletResponse response) throws IOException {
        if (!"all".equals(scope) && (filter.userId() == null || filter.userId().isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "导出我的会话需指定用户 ID");
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Disposition", "attachment; filename=conversations.xlsx");
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        if (!exportService.write(filter, response.getOutputStream())) response.setStatus(204);
    }

    /** 按 conversationId 返回全部轮次的事件，查无会话时返回 404。 */
    @GetMapping("/{conversationId}")
    public ResponseEntity<Map<String, Object>> getDetail(
            @PathVariable("conversationId") String conversationId) {
        Map<String, Object> detail = traceQueryService.getDetail(conversationId);
        if (detail == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "conversation not found: " + conversationId);
        }
        return ResponseEntity.ok(detail);
    }

    /** 把完整 PRE_REASONING 事件转换为可直接提交给 /v1/chat/completions 的请求体。 */
    @PostMapping("/convert/chat-completions")
    public JsonNode convertChatCompletions(@RequestBody JsonNode preReasoningEvent) {
        return chatCompletionConverter.convert(preReasoningEvent);
    }
}
