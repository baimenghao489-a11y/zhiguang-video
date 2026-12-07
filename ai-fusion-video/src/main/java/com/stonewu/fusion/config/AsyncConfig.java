package com.stonewu.fusion.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.annotation.EnableAsync;

import java.util.concurrent.Executor;

/**
 * 异步任务配置 - 启用 @Async 支持，并定义视频合成专用执行器。
 * <p>
 * 使用 Spring Boot 3.2+ 的 {@link SimpleAsyncTaskExecutor} 配合 JDK 21 虚拟线程：
 * <ul>
 * <li>{@code setVirtualThreads(true)} - 每个任务在独立虚拟线程中运行，轻量无开销</li>
 * <li>{@code setConcurrencyLimit(n)} - 内置并发节流，限制 ffmpeg 同时合成数量避免 CPU 过载</li>
 * </ul>
 * 相比传统 {@code ThreadPoolTaskExecutor}，虚拟线程停机时自动中断，不会阻塞 JVM 退出。
 */
@Configuration
@EnableAsync
@Slf4j
public class AsyncConfig {

    private static final int MVC_ASYNC_QUEUE_CAPACITY = 512;
    private static final int AGENT_WORKSPACE_MIGRATION_QUEUE_CAPACITY = 8;

    /**
     * ffmpeg 合成任务最大并发数。
     * <p>
     * 默认值 {@code 0} 表示根据 CPU 核心数自动计算：
     * 由于 ffmpeg libx264 编码（-preset veryfast）单进程约占 2~4 核，
     * 默认取 {@code max(1, availableProcessors / 4)}，在保证合成效率的同时避免 CPU 过载。
     * <p>
     * 示例：4 核 → 1 并发，8 核 → 2 并发，16 核 → 4 并发，32 核 → 8 并发。
     */
    @Value("${app.video-compose.max-concurrent:0}")
    private int maxConcurrent;

    @Bean(name = "videoComposeExecutor")
    public Executor videoComposeExecutor() {
        int limit = resolveMaxConcurrent();

        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("video-compose-");
        executor.setVirtualThreads(true);
        executor.setConcurrencyLimit(limit);

        log.info("[AsyncConfig] 视频合成执行器: virtualThreads=true, concurrencyLimit={} (CPU 核心数={})",
                limit, Runtime.getRuntime().availableProcessors());
        return executor;
    }

    /**
     * Bounded executor used by Spring MVC for reactive return values and SSE async dispatch.
     * It is intentionally separate from AgentScope's state/journal/model/tool schedulers.
     */
    @Bean(name = "mvcAsyncExecutor")
    public ThreadPoolTaskExecutor mvcAsyncExecutor() {
        int processors = Runtime.getRuntime().availableProcessors();
        int corePoolSize = Math.max(4, Math.min(16, processors));
        int maxPoolSize = Math.max(corePoolSize, Math.min(64, processors * 2));

        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(MVC_ASYNC_QUEUE_CAPACITY);
        executor.setKeepAliveSeconds(60);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setThreadNamePrefix("mvc-async-");

        log.info("[AsyncConfig] MVC 异步执行器: corePoolSize={}, maxPoolSize={}, queueCapacity={}",
                corePoolSize, maxPoolSize, MVC_ASYNC_QUEUE_CAPACITY);
        return executor;
    }

    @Bean(name = "agentWorkspaceMigrationExecutor")
    public ThreadPoolTaskExecutor agentWorkspaceMigrationExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(AGENT_WORKSPACE_MIGRATION_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("agent-workspace-migration-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }

    /**
     * 分镜检查/补全任务执行器。
     * <p>
     * 补全会同步等待模型返回，单次可达数分钟，属于 IO 等待而非计算，
     * 因此线程数按「同时最多几个补全」而不是 CPU 核数来定：
     * 核心 2、最大 4，其余排队。队列给足 64，避免用户连续点击时任务被拒绝。
     * <p>
     * 不使用 {@link SimpleAsyncTaskExecutor} 的并发上限：它通过阻塞提交线程来限流，
     * 会把「提交任务」这个本应毫秒级返回的接口一起卡住。
     */
    @Bean(name = "storyboardTaskExecutor")
    public ThreadPoolTaskExecutor storyboardTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(64);
        executor.setKeepAliveSeconds(120);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setThreadNamePrefix("storyboard-task-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        log.info("[AsyncConfig] 分镜任务执行器: corePoolSize=2, maxPoolSize=4, queueCapacity=64");
        return executor;
    }

    private int resolveMaxConcurrent() {
        if (maxConcurrent > 0) {
            return maxConcurrent;
        }
        // 自动计算：每个 ffmpeg 进程约占 4 核（libx264 -preset veryfast），至少保留 1 个并发
        return Math.max(1, Runtime.getRuntime().availableProcessors() / 4);
    }
}
