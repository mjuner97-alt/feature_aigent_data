SELECT
    c.uid AS userId,
    e.conversation_id AS `会话ID`,
    e.question AS userInput
FROM
(
    SELECT conversation_id, trace_id, timestamp, event_id,
           JSONExtractString(event_json, 'text') AS question
    FROM trace_event
    WHERE event_type = 'USER_INPUT'
      -- 分区范围略放宽以兼容服务器时区，实际时间按北京时间左闭右开。
      AND event_date BETWEEN toMonday(now('Asia/Shanghai')) - 5 AND toMonday(now('Asia/Shanghai')) + 3
      AND timestamp >= toDateTime(toMonday(now('Asia/Shanghai')) - 4, 'Asia/Shanghai')
      AND timestamp < toDateTime(toMonday(now('Asia/Shanghai')) + 3, 'Asia/Shanghai')
) AS e
ALL INNER JOIN
(
    -- 每轮只取一个用户，避免同一会话多轮提问相互重复关联。
    SELECT conversation_id, trace_id, any(user_id) AS uid
    FROM trace_conversation
    WHERE environment = 'prod'
      AND event_date BETWEEN toMonday(now('Asia/Shanghai')) - 5 AND toMonday(now('Asia/Shanghai')) + 3
    GROUP BY conversation_id, trace_id
) AS c ON e.conversation_id = c.conversation_id AND e.trace_id = c.trace_id
WHERE match(e.question, '[^[:space:]]')
ORDER BY c.uid, e.conversation_id, e.timestamp, e.trace_id, e.event_id
