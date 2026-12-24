package com.agentscopea2a.v2.trace.model;

import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 列表、计数和导出共享的会话条件。日期为北京时间的自然日，包含首尾两天。 */
public record TraceFilter(String source, String userId, String keyword, String environment,
                          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
                          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
    /** 校验请求日期，拒绝反向区间，避免误导为空结果。 */
    public TraceFilter {
        if (startDate != null && endDate != null && startDate.isAfter(endDate)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "开始日期不能晚于结束日期");
        }
    }
}
