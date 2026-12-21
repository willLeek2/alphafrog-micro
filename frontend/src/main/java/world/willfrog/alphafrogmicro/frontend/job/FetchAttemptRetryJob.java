package world.willfrog.alphafrogmicro.frontend.job;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.frontend.service.FetchControlService;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 瞬时错误自动重试扫描任务（impl-contract.md 第 4.7 / 5 节）。
 *
 * <p>每秒 tick 一次（{@link Scheduled} fixedDelay=1000ms），每次 tick 读取热配置
 * {@code retry_scan_interval_seconds}（默认 10 秒）判断是否到时间，所以修改配置无需重启即可生效。
 * 同一时刻只允许一个扫描在跑（{@link AtomicBoolean} 防重叠），扫描异常只记日志不影响下一次 tick。</p>
 *
 * <p>可用配置 {@code alphafrog.fetch-control.scheduling.enabled=false} 整体关闭（测试环境用）。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(prefix = "alphafrog.fetch-control.scheduling", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class FetchAttemptRetryJob {

    private final FetchControlService fetchControlService;
    private final AdminFetchConfig adminFetchConfig;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile long lastRunMillis = 0L;

    @Scheduled(fixedDelay = 1000L)
    public void tick() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            int intervalSeconds = Math.max(1, adminFetchConfig.current().retryScanIntervalSeconds());
            if (lastRunMillis != 0L && now - lastRunMillis < intervalSeconds * 1000L) {
                return;
            }
            lastRunMillis = now;
            fetchControlService.runDueRetries();
        } catch (Exception e) {
            log.error("FetchAttemptRetryJob 扫描到期重试异常", e);
        } finally {
            running.set(false);
        }
    }

    /** 测试用：强制立即执行一次扫描（忽略间隔）。 */
    public void runOnce() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            lastRunMillis = System.currentTimeMillis();
            fetchControlService.runDueRetries();
        } finally {
            running.set(false);
        }
    }

    public boolean isRunning() {
        return running.get();
    }
}
