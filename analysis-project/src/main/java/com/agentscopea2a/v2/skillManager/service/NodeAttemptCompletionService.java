package com.agentscopea2a.v2.skillManager.service;

import com.agentscopea2a.v2.skillManager.entity.FlowExecutionStatus;
import com.agentscopea2a.v2.skillManager.entity.FlowNodeExecutionStatus;
import com.agentscopea2a.v2.skillManager.entity.SkillFlowNodeExecution;
import com.agentscopea2a.v2.skillManager.mapper.SkillFlowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/** Applies a node result only while the originating attempt still owns the node lease. */
@Service
public class NodeAttemptCompletionService {

    private final SkillFlowMapper mapper;

    public NodeAttemptCompletionService(SkillFlowMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional("gaussCustomerTransactionManager")
    public boolean completeSuccess(SkillFlowNodeExecution node, int attempt, String leaseOwner,
                                   String resultJson, LocalDateTime completedAt) {
        node.setStatus(FlowNodeExecutionStatus.SUCCESS);
        node.setResultJson(resultJson);
        node.setErrorCode(null);
        node.setErrorMessage(null);
        node.setNextRunAt(null);
        node.setCompletedAt(completedAt);
        return complete(node, attempt, leaseOwner, completedAt);
    }

    @Transactional("gaussCustomerTransactionManager")
    public boolean completeFailure(SkillFlowNodeExecution node, int attempt, String leaseOwner,
                                   boolean retryable, String errorCode, String errorMessage,
                                   LocalDateTime completedAt) {
        node.setErrorCode(errorCode);
        node.setErrorMessage(errorMessage);
        node.setStatus(retryable ? FlowNodeExecutionStatus.RETRY_WAIT : FlowNodeExecutionStatus.FAILED);
        node.setCompletedAt(retryable ? null : completedAt);
        return complete(node, attempt, leaseOwner, completedAt);
    }

    /**
     * 结束已失联且重试次数用尽的尝试，在同一事务内更新节点和尝试审计。
     *
     * @param node 调度扫描读到的节点快照
     * @param now 调度扫描时间
     * @return 本次成功结束节点时返回 true，状态已被其他执行者更新时返回 false
     */
    @Transactional("gaussCustomerTransactionManager")
    public boolean expireExhausted(SkillFlowNodeExecution node, LocalDateTime now) {
        node.setNextRunAt(null);
        if (!completeFailure(node, node.getAttemptCount(), node.getLeaseOwner(), false,
                "LEASE_EXPIRED", "Worker lease expired before completion", now)) {
            return false;
        }
        mapper.failRunningAttemptsForNode(node.getId(), now);
        return true;
    }

    private boolean complete(SkillFlowNodeExecution node, int attempt, String leaseOwner, LocalDateTime completedAt) {
        var execution = mapper.selectFlowExecutionForUpdate(node.getFlowExecutionId());
        if (execution == null) return false;
        if (execution.getStatus() == FlowExecutionStatus.CANCEL_REQUESTED ||
            execution.getStatus() == FlowExecutionStatus.CANCELLED) {
            node.setStatus(FlowNodeExecutionStatus.CANCELLED);
            node.setResultJson(null);
            node.setErrorCode(null);
            node.setErrorMessage(null);
            node.setNextRunAt(null);
            node.setCompletedAt(completedAt);
        }
        clearLease(node);
        return mapper.completeNodeAttempt(node, attempt, leaseOwner) == 1;
    }

    private static void clearLease(SkillFlowNodeExecution node) {
        node.setLeaseOwner(null);
        node.setLeaseExpiresAt(null);
    }
}
