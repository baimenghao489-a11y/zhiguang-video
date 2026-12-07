package com.stonewu.fusion.service.replica;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 启动时回收孤儿「处理中」复刻任务。
 * 解析/生成/改编都是异步或 SSE 线程，服务重启后这些线程丢失，
 * 但任务会停在占用态导致无法删除或重试，这里统一重置。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReplicaJobRecovery {

    private final ReplicaService replicaService;

    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        try {
            replicaService.recoverInterruptedJobs();
        } catch (Exception e) {
            log.error("[Replica] 启动回收孤儿任务失败", e);
        }
    }
}
