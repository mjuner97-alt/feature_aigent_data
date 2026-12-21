package com.agentscopea2a.config;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.agentscopea2a.v2.skillManager.service.FlowSchedulerGuard;

/** 控制自动调度回调；长任务执行维护由协调器按触发类型检查开关。 */
@Aspect
@Component
public class ScheduledExecutionGuardAspect {
    private final FlowSchedulerGuard schedulerGuard;

    public ScheduledExecutionGuardAspect(FlowSchedulerGuard schedulerGuard) {
        this.schedulerGuard = schedulerGuard;
    }

    /**
     * 检查定时回调是否允许执行。协调器的恢复和取消处理也服务于手动任务，由协调器自行筛选。
     *
     * @param joinPoint 待执行的定时方法
     * @param scheduled 定时方法的调度注解
     * @return 定时方法的返回值，跳过时返回 null
     * @throws Throwable 定时方法抛出的异常
     */
    @Around("@annotation(scheduled)"
        + " && !execution(* com.agentscopea2a.v2.skillManager.service.FlowCoordinator.scan(..))"
        + " && !execution(* com.agentscopea2a.v2.skillManager.service.FlowCoordinator.interruptCancelledCalls(..))")
    public Object guardScheduledExecution(ProceedingJoinPoint joinPoint, Scheduled scheduled) throws Throwable {
        if (!schedulerGuard.isAllowed()) {
            return null;
        }
        return joinPoint.proceed();
    }
}
