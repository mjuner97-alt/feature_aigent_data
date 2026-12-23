package com.agentscopea2a.v2.skillManager.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 流程定义级指标就绪预检返回体(手动执行前查,区别于执行记录级的就绪查询)。
 * status 为就绪状态，无记录时 NOT_READY。affectedNodeKeys 保留节点顺序，
 * affectedNodeNames 按节点编号提供展示名称，空名称仅展示编号。
 * dataDate 为预检日期，readyAt 为实际就绪时间，均按北京时间展示。
 */
public record FlowMetricReadinessDto(Long metricId, String metricCode, String metricName,
                                     String status, List<String> affectedNodeKeys,
                                     Map<String, String> affectedNodeNames,
                                     @JsonFormat(pattern = "yyyy-MM-dd") LocalDate dataDate,
                                     @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime readyAt) {}
