package world.willfrog.agent.tools.python;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.artifact.AgentRunArtifact;
import world.willfrog.agent.platform.artifact.AgentRunArtifactPersister;
import world.willfrog.agent.platform.artifact.ArtifactFilenameSanitizer;
import world.willfrog.agent.platform.artifact.PersistentArtifactRegistry;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.storage.AgentStoragePaths;
import world.willfrog.alphafrogmicro.sandbox.idl.CollectedArtifactFile;
import world.willfrog.alphafrogmicro.sandbox.idl.SkippedArtifactFile;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.zip.GZIPInputStream;

/**
 * 014-new-03：把沙箱收割回传的交付文件落盘并幂等登记为 run_output 运行产物。
 *
 * <p>三个终态出口共用这一个实现：生产同步路径（terminalSideEffect 回调）、等待组
 * 接回路径（TerminalFormatContextFactory）、挂起恢复路径（WaitMemberResultReceiver，与
 * finance 同位处理）。任何一步失败只 warn 跳过该文件，不影响任务结果——与惰性
 * 注册（AgentArtifactService）的降级语义一致。</p>
 */
@Component
public class RunOutputArtifactHarvester {

    private static final Logger log = LoggerFactory.getLogger(RunOutputArtifactHarvester.class);

    /** 014-new-03：收割产物的登记类型。不进 EVENT_DERIVED_TYPES，保留登记表自管的 TTL/清理语义。 */
    public static final String RUN_OUTPUT_ARTIFACT_TYPE = "run_output";

    /** 配置 <=0（永不过期）时的 TTL 上界，对齐惰性注册先例的取值。 */
    private static final long UNLIMITED_TTL_HOURS = 24L * 365L;

    @Autowired(required = false)
    private PersistentArtifactRegistry persistentArtifactRegistry;

    @Autowired(required = false)
    private AgentStoragePaths agentStoragePaths;

    @Autowired(required = false)
    private AgentRunMapper agentRunMapper;

    @Autowired(required = false)
    private AgentRunArtifactPersister agentRunArtifactPersister;

    /** 收割登记 TTL：normal/admin 两档 retention 取长档 ×24 小时（配置键与惰性注册先例一致）。 */
    @Value("${agent.artifact.retention-days.normal:7}")
    private int artifactNormalRetentionDays;

    @Value("${agent.artifact.retention-days.admin:30}")
    private int artifactAdminRetentionDays;

    /**
     * CR 建议：解压读取上界（与单文件收割上限同键同默认）。诚实流程里 sizeBytes
     * 与 gzip 出自同一份 payload，本界不触发；被攻陷的沙箱构造小体积、解压后极大
     * 的报文时会在此截住，防止解压耗尽内存。读到上界再加 1 字节即判超限拒绝。
     */
    @Value("${agent.artifact.download.max-bytes:10485760}")
    private long gunzipMaxBytes = 10485760L;

    /**
     * 收割入口。响应里没有收割字段（开关未开、失败路径、旧版本沙箱）时零动作；
     * 有跳过文件时无论是否收集到文件，都先打印逐文件跳过原因（全部被跳过的场景
     * 也不能没有观测线索）。
     *
     * @param runId   产物归属的 run
     * @param userId 调用方已知的归属用户；为空时查 Run 记录补齐
     * @param result  沙箱终态结果响应
     */
    public void harvest(String runId, String userId, TaskResultResponse result) {
        if (result == null) {
            return;
        }
        // 跳过原因必须先于「已收集数为 0」的早退打印：全部文件都被跳过时（如单文件超限），
        // 早退会吞掉跳过原因，agent 侧就没有任何可观测线索（c1 泳道实测教训）。
        for (SkippedArtifactFile skipped : result.getSkippedArtifactsList()) {
            log.info("沙箱收割跳过一个产物文件: runId={} taskId={} filename={} reason={}",
                    runId, result.getTaskId(), skipped.getFilename(), skipped.getReason());
        }
        if (result.getCollectedArtifactsCount() == 0) {
            return;
        }
        if (persistentArtifactRegistry == null || agentStoragePaths == null) {
            log.warn("收割产物登记接线缺失，本次产物不落盘: runId={} taskId={} registryReady={} storagePathsReady={}",
                    runId, result.getTaskId(), persistentArtifactRegistry != null, agentStoragePaths != null);
            return;
        }
        String taskId = result.getTaskId();
        // runId / taskId 会拼进落盘路径，与文件名一样只允许纯 basename（防路径逃逸）。
        if (!isSafeArtifactFileName(runId) || !isSafeArtifactFileName(taskId)) {
            log.warn("收割产物的 runId/taskId 含路径成分，拒绝落盘: runId={} taskId={}", runId, taskId);
            return;
        }
        String owner = firstNonBlank(userId, userIdOfRun(runId));
        if (owner == null || owner.isBlank()) {
            log.warn("收割产物登记缺少归属用户，跳过: runId={} taskId={}", runId, taskId);
            return;
        }
        long ttlHours = runOutputTtlHours();
        // 落盘根必须位于 artifactRoot 内（登记表 external 路径校验只认这个根），
        // 目录按任务身份分层：同 run 不同任务的同名文件互不覆盖。
        Path artifactRoot = agentStoragePaths.artifactRoot().toAbsolutePath().normalize();
        Path taskDir = artifactRoot.resolve(RUN_OUTPUT_ARTIFACT_TYPE).resolve(runId).resolve(taskId);
        String toolCallId = firstNonBlank(AgentContext.getToolCallId(), null);
        ArtifactFilenameSanitizer.Sequence sequence = new ArtifactFilenameSanitizer.Sequence();
        for (CollectedArtifactFile collected : result.getCollectedArtifactsList()) {
            harvestOneFile(runId, owner, taskId, toolCallId, collected, artifactRoot, taskDir, ttlHours, sequence);
        }
    }

    /** 单个收割文件：解压 → 校验大小与哈希 → 落盘 → 幂等登记 Redis → 写入主库；任一步失败只 warn 跳过该文件，写库失败不影响收割成功。 */
    private void harvestOneFile(String runId, String userId, String taskId, String toolCallId,
                                CollectedArtifactFile collected, Path artifactRoot, Path taskDir, long ttlHours,
                                ArtifactFilenameSanitizer.Sequence sequence) {
        String filename = collected.getFilename();
        if (!isSafeArtifactFileName(filename)) {
            log.warn("收割产物文件名不是纯文件名（拒绝路径分隔符），跳过: runId={} taskId={} filename={}",
                    runId, taskId, filename);
            return;
        }
        byte[] raw;
        try {
            raw = gunzip(collected.getGzipData().toByteArray());
        } catch (IOException decompressFailure) {
            log.warn("收割产物解压失败，跳过: runId={} taskId={} filename={} err={}",
                    runId, taskId, filename, decompressFailure.getMessage());
            return;
        }
        if (collected.getSizeBytes() > 0 && collected.getSizeBytes() != raw.length) {
            log.warn("收割产物大小与沙箱上报不一致，跳过: runId={} taskId={} filename={} reportedBytes={} actualBytes={}",
                    runId, taskId, filename, collected.getSizeBytes(), raw.length);
            return;
        }
        String actualSha256 = sha256Hex(raw);
        if (!collected.getSha256().isBlank()
                && !collected.getSha256().equalsIgnoreCase(actualSha256)) {
            log.warn("收割产物哈希与沙箱上报不一致，跳过: runId={} taskId={} filename={} reportedSha256={} actualSha256={}",
                    runId, taskId, filename, collected.getSha256(), actualSha256);
            return;
        }
        Path target;
        try {
            Files.createDirectories(taskDir);
            target = taskDir.resolve(filename).normalize();
            if (!target.startsWith(taskDir)) {
                log.warn("收割产物目标路径越出任务目录，跳过: runId={} taskId={} filename={}",
                        runId, taskId, filename);
                return;
            }
            Files.write(target, raw);
        } catch (IOException writeFailure) {
            log.warn("收割产物落盘失败，跳过登记: runId={} taskId={} filename={} err={}",
                    runId, taskId, filename, writeFailure.getMessage());
            return;
        }
        try {
            // 幂等键 = (runId, type, logicalId, path)：任务重试/重复收割返回同一 artifactId，零重写。
            String displayName = ArtifactFilenameSanitizer.toDisplayName(filename, sequence);
            persistentArtifactRegistry.registerExternalIdempotent(
                    runId, userId, RUN_OUTPUT_ARTIFACT_TYPE,
                    taskId + "/" + filename, displayName, target, ttlHours);
            log.info("收割产物已登记: runId={} taskId={} filename={} path={} ttlHours={}",
                    runId, taskId, filename, target, ttlHours);
        } catch (Exception registrationFailure) {
            log.warn("收割产物登记失败（不影响任务结果）: runId={} taskId={} filename={} err={}",
                    runId, taskId, filename, registrationFailure.getMessage());
        }
        persistHarvestedFile(runId, userId, taskId, toolCallId, filename, artifactRoot, target, raw, actualSha256);
    }

    /**
     * 落盘成功后把元数据写入主库。相对路径只相对 artifactRoot。写库失败只记警告，
     * 文件已经在磁盘上，Redis 登记路径也不回滚。
     */
    private void persistHarvestedFile(String runId, String userId, String taskId, String toolCallId,
                                      String filename, Path artifactRoot, Path target,
                                      byte[] raw, String checksum) {
        if (agentRunArtifactPersister == null) {
            log.warn("收割产物主库写入接线缺失，本次只保留落盘: runId={} taskId={} filename={}",
                    runId, taskId, filename);
            return;
        }
        try {
            String relativePath = relativeToArtifactRoot(artifactRoot, target);
            AgentRunArtifact row = AgentRunArtifact.builder()
                    .artifactId(AgentRunArtifact.stableArtifactId(runId, taskId, filename))
                    .runId(runId)
                    .userId(userId)
                    .taskId(taskId)
                    .toolCallId(blankToNull(toolCallId))
                    .artifactType(AgentRunArtifact.TYPE_RUN_OUTPUT)
                    .filename(filename)
                    .relativePath(relativePath)
                    .contentType(AgentRunArtifact.contentTypeForFilename(filename))
                    .sizeBytes((long) raw.length)
                    .checksum(checksum)
                    .source(AgentRunArtifact.SOURCE_SANDBOX_HARVEST)
                    .build();
            agentRunArtifactPersister.persist(row);
        } catch (Exception persistFailure) {
            log.warn("收割产物写入主库失败（不影响任务结果）: runId={} taskId={} filename={} err={}",
                    runId, taskId, filename, persistFailure.getMessage());
        }
    }

    /** 相对路径只用正斜杠，且必须落在 artifactRoot 之内。 */
    static String relativeToArtifactRoot(Path artifactRoot, Path target) {
        Path relative = artifactRoot.relativize(target.toAbsolutePath().normalize());
        String path = relative.toString().replace('\\', '/');
        if (path.isBlank() || path.startsWith("..") || path.startsWith("/")) {
            throw new IllegalArgumentException("artifact path is not relative to artifactRoot");
        }
        return path;
    }

    /**
     * 收割登记的归属用户。前台路径优先用调用方传入值；查 Run 记录时先按部署身份查，
     * 部署身份不可用（挂起恢复等后台线程没有可信 ThreadLocal）时退回按主键查——
     * 对齐 ToolJobEventHookImpl 的后台直读先例。
     */
    private String userIdOfRun(String runId) {
        if (agentRunMapper == null) {
            return null;
        }
        try {
            AgentRun run = agentRunMapper.findById(runId);
            return run == null ? null : run.getUserId();
        } catch (Exception lookupFailure) {
            log.warn("查询 Run 归属用户失败: runId={} err={}", runId, lookupFailure.getMessage());
            return null;
        }
    }

    /**
     * 收割产物注册 TTL。按惰性注册先例（AgentArtifactService.registrationTtlHours）
     * 同式重算：取 normal/admin 两档 retention 的长档 ×24 小时；配置 <=0（永不过期）时取一年上界。
     */
    private long runOutputTtlHours() {
        long days = Math.max(artifactNormalRetentionDays, artifactAdminRetentionDays);
        if (days <= 0) {
            return UNLIMITED_TTL_HOURS;
        }
        return days * 24L;
    }

    /** 收割产物文件名只允许纯 basename：非空、无两种路径分隔符、不是本目录/上级目录引用。 */
    private static boolean isSafeArtifactFileName(String filename) {
        if (filename == null || filename.isBlank()) {
            return false;
        }
        return !filename.contains("/") && !filename.contains("\\")
                && !".".equals(filename) && !"..".equals(filename);
    }

    /** 解 gzip 得到原始字节；坏输入（非 gzip 流/截断/解压超过上界）抛 IOException 由调用方降级。 */
    private byte[] gunzip(byte[] gzipBytes) throws IOException {
        long bound = gunzipMaxBytes > 0 ? gunzipMaxBytes : 10485760L;
        try (ByteArrayInputStream byteIn = new ByteArrayInputStream(gzipBytes);
             GZIPInputStream gzipIn = new GZIPInputStream(byteIn);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = gzipIn.read(buffer)) != -1) {
                total += read;
                if (total > bound) {
                    // 多读 1 字节即判超限：宁可拒绝该文件，不给解压炸弹留内存。
                    throw new IOException("decompressed size exceeds bound " + bound);
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /** 原始字节的 SHA-256 十六进制串（不带 sha256: 前缀，与 Python 侧 hexdigest 对齐）。 */
    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes == null ? new byte[0] : bytes);
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
