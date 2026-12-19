package world.willfrog.alphafrogmicro.frontend.job;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.frontend.service.FetchControlService;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 租约恢复 + PENDING 补偿派发扫描任务（impl-contract.md 第 4.7 节）。
 *
 * <p>每秒 tick 一次，读取热配置里两个周期：</p>
 * <ul>
 *   <li>{@code lease_scan_interval_seconds}（默认 30 秒）：执行 {@link FetchControlService#runLeaseRecoveryScan()}，
 *       包括 PENDING 尝试派发超时（{@code lease_ttl_seconds} 未变 RUNNING）、RUNNING/CANCELLING 尝试租约过期
 *       （心跳超时）、以及 CANCELLING 批次的计数收尾；</li>
 *   <li>{@code pending_scan_interval_seconds}（默认 30 秒）：执行
 *       {@link FetchControlService#runPendingCompensationScan()}，对活跃批次下遗留的 PENDING 任务补做派发
 *       （例如第一轮派发到达容量/速率上限后未提交的任务，或者进程重启前未发完的任务）。</li>
 * </ul>
 *
 * <p>两个扫描各自有防重叠开关（{@link AtomicBoolean}），互不阻塞；任何异常只记日志，不影响后续 tick。
 * 可用配置 {@code alphafrog.fetch-control.scheduling.enabled=false} 整体关闭（测试环境用）。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(prefix = "alphafrog.fetch-control.scheduling", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class FetchLeaseRecoveryJob {

    private final FetchControlService fetchControlService;
    private final AdminFetchConfig adminFetchConfig;

    private final AtomicBoolean leaseRunning = new AtomicBoolean(false);
    private final AtomicBoolean pendingRunning = new AtomicBoolean(false);
    private final AtomicBoolean pendingCompensationRunning = new AtomicBoolean(false);
    private volatile long lastLeaseRunMillis = 0L;
    private volatile long lastPendingRunMillis = 0L;

    @Scheduled(fixedDelay = 1000L)
    public void tick() {
        AdminFetchSettings settings;
        try {
            settings = adminFetchConfig.current();
        } catch (Exception e) {
            log.error("FetchLeaseRecoveryJob 读取热配置失败", e);
            return;
        }
        long now = System.currentTimeMillis();
        int leaseInterval = Math.max(1, settings.leaseScanIntervalSeconds()) * 1000;
        if (leaseRunning.compareAndSet(false, true)) {
            try {
                if (lastLeaseRunMillis == 0L || now - lastLeaseRunMillis >= leaseInterval) {
                    lastLeaseRunMillis = now;
                    fetchControlService.runLeaseRecoveryScan();
                }
            } catch (Exception e) {
                log.error("FetchLeaseRecoveryJob 租约恢复扫描异常", e);
            } finally {
                leaseRunning.set(false);
            }
        }
        int pendingInterval = Math.max(1, settings.pendingScanIntervalSeconds()) * 1000;
        if (pendingRunning.compareAndSet(false, true)) {
            try {
                if (lastPendingRunMillis == 0L || now - lastPendingRunMillis >= pendingInterval) {
                    lastPendingRunMillis = now;
                    fetchControlService.runPendingCompensationScan();
                }
            } catch (Exception e) {
                log.error("FetchLeaseRecoveryJob PENDING 补偿派发扫描异常", e);
            } finally {
                pendingRunning.set(false);
            }
        }
    }

    /** 测试用：立即执行一次租约恢复扫描（忽略间隔与防重叠）。 */
    public void runLeaseScanOnce() {
        lastLeaseRunMillis = System.currentTimeMillis();
        fetchControlService.runLeaseRecoveryScan();
    }

    /** 测试用：立即执行一次 PENDING 补偿派发扫描（忽略间隔与防重叠）。 */
    public void runPendingCompensationOnce() {
        lastPendingRunMillis = System.currentTimeMillis();
        fetchControlService.runPendingCompensationScan();
    }

    public boolean isLeaseScanRunning() {
        return leaseRunning.get();
    }

    public boolean isPendingScanRunning() {
        return pendingRunning.get();
    }

    public boolean isPendingCompensationRunning() {
        return pendingCompensationRunning.get();
    }
}
