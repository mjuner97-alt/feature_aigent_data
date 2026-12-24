package com.agentscopea2a.v2.trace.service;

import com.agentscopea2a.v2.auth.mapper.DeveloperPlPersonInfoMapper;
import com.agentscopea2a.v2.trace.model.TraceConversation;
import java.util.List;
import java.util.Map;

/** 列表和导出按完整统一认证号匹配提问人，保留账号前导零，不按姓名猜测身份。 */
final class TraceUserNames {
    private TraceUserNames() {}

    /** 只批量查询本次请求尚未遇到的账号，包括查无姓名的账号也缓存，避免重复访问人员库。 */
    static void load(DeveloperPlPersonInfoMapper people, List<TraceConversation> rounds, Map<String,String> names) {
        var ids = rounds.stream().map(TraceConversation::getUserId)
                .filter(id -> id != null && !id.isBlank() && !names.containsKey(id)).distinct().toList();
        if (ids.isEmpty()) return;
        for (var p : people.selectNamesByUserIds(ids)) {
            if (p.getName() != null && !p.getName().isBlank()) names.putIfAbsent(p.getUserId(), p.getName().trim());
        }
        ids.forEach(id -> names.putIfAbsent(id, ""));
    }
}
