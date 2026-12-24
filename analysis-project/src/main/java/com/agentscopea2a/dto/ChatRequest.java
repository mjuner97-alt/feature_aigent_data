/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.agentscopea2a.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * Inbound payload for {@code POST /ai/chat}.
 *
 * <p>All identity fields are optional on the wire; defaults are filled in
 * by the streaming service.
 *
 * <ul>
 *   <li>Missing {@code conversationId} → service generates a UUID. When provided it is forwarded
 *       to the model so multi-turn context is preserved.
 *   <li>Missing {@code agentId} → defaults to {@code "7"}; {@code agentName} → {@code "QA助手"};
 *       {@code formType} → {@code "HXY"}.
 *   <li>Missing {@code agentId} but non-blank {@code chatId} → {@code conversationId} is set from
 *       {@code chatId} (so legacy clients that only know about a chat handle still get session
 *       continuity).
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatRequest {

    private String conversationId;

    /** 前端 /ai/V2/chat 发送 snake_case 的 user_id;此处显式映射,避免落为 anonymous。 */
    @JsonProperty("user_id")
    @JsonAlias("userId")
    private String userId;

    private String agentId;

    private String agentName;

    private String fromType;

    private String sessionId;

    @com.fasterxml.jackson.annotation.JsonAlias("input")
    private String question;

    /** iform 弹窗表单直执行载荷：非空时 chat 管线跳过 LLM/planAll，按 scriptId 直接执行脚本。 */
    private String scriptId;

    private Map<String, Object> iformParams;

    /** qform 问数弹窗多脚本直执行载荷（2026/12/21 问数方案 §7.2，拍板⑤）：非空时逐脚本
     *  白名单过滤（挂启用问数模块校验）后走 runDirectExecutionMulti 复用多执行显示与围栏。 */
    private java.util.List<ScriptExecPayload> scripts;

    /** scripts 数组元素：单脚本直执行载荷。 */
    @lombok.Data
    @lombok.Builder
    @lombok.NoArgsConstructor
    @lombok.AllArgsConstructor
    public static class ScriptExecPayload {
        private String scriptId;
        private Map<String, Object> params;
    }
}
