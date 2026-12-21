package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.google.protobuf.ByteString;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.artifact.AgentRunArtifact;
import world.willfrog.agent.platform.artifact.ArtifactFilenameSanitizer;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunArtifactMapper;
import world.willfrog.agent.platform.service.AgentArtifactService;
import world.willfrog.agent.platform.service.SnapshotPartService;
import world.willfrog.agent.platform.service.SnapshotPartsMeta;
import world.willfrog.agent.platform.storage.AgentStoragePaths;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactPartMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactPartsMetaMessage;
import world.willfrog.alphafrogmicro.agent.idl.DownloadAgentArtifactRequest;
import world.willfrog.alphafrogmicro.agent.idl.DownloadAgentArtifactResponse;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentArtifactPartRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentArtifactPartsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentArtifactsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentArtifactsResponse;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class LangchainArtifactFacadeService {

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final long RUN_OUTPUT_NAME_CACHE_MS = 3000L;
    private final ConcurrentHashMap<String, CachedRunOutputNames> runOutputNameCache = new ConcurrentHashMap<>();

    private final LangchainRunReadService runReadService;
    private final AgentArtifactService artifactService;
    private final SnapshotPartService snapshotPartService;
    private final AgentRunArtifactMapper runArtifactMapper;
    private final AgentStoragePaths storagePaths;

    @Value("${agent.artifact.download.max-bytes:10485760}")
    private long downloadMaxBytes = 10485760L;

    public ListAgentArtifactsResponse listArtifacts(ListAgentArtifactsRequest request) {
        AgentRun run = requireReadableRun(request.getId(), request.getUserId(), request.getIsAdmin());
        if (!generateArtifactsRequested(run)) {
            // artifact 默认关闭。未请求的 Run 查询 artifact 列表返回空列表，
            // 且不触发 AgentArtifactService 的惰性注册。
            return ListAgentArtifactsResponse.newBuilder().build();
        }
        List<AgentArtifactMessage> items = new ArrayList<>();
        List<AgentRunArtifact> rows = runArtifactMapper.listByRunId(run.getId());
        Map<String, String> displayNames = displayNamesForRunOutput(rows);
        runOutputNameCache.put(run.getId(), new CachedRunOutputNames(
                System.currentTimeMillis() + RUN_OUTPUT_NAME_CACHE_MS, displayNames));
        for (AgentRunArtifact row : rows) {
            items.add(toRunOutputMessage(row, displayNames.get(row.getArtifactId())));
        }
        for (AgentArtifactMessage item : artifactService.listArtifacts(
                run,
                request.getIsAdmin(),
                !request.getSkipLazyRegistration())) {
            if (AgentRunArtifact.TYPE_RUN_OUTPUT.equals(item.getType())) {
                continue;
            }
            items.add(item);
        }
        return ListAgentArtifactsResponse.newBuilder().addAllItems(items).build();
    }

    public DownloadAgentArtifactResponse downloadArtifact(DownloadAgentArtifactRequest request) {
        try {
            AgentRunArtifact row = runArtifactMapper.findByArtifactId(request.getArtifactId());
            if (row != null) {
                AgentRun run = requireReadableRun(row.getRunId(), request.getUserId(), request.getIsAdmin());
                requireArtifactsEnabled(run);
                byte[] content = readRunOutputBytes(row, true);
                return DownloadAgentArtifactResponse.newBuilder()
                        .setArtifactId(nvl(row.getArtifactId()))
                        .setFilename(displayNameOf(row))
                        .setContentType(nvl(row.getContentType()))
                        .setContent(ByteString.copyFrom(content))
                        .setSuccess(true)
                        .setErrorCode(AgentFacadeFailures.OK)
                        .setMessage("")
                        .build();
            }
            String runId = artifactService.extractRunId(request.getArtifactId());
            AgentRun run = requireReadableRun(runId, request.getUserId(), request.getIsAdmin());
            requireArtifactsEnabled(run);
            AgentArtifactService.ArtifactContent artifact = artifactService.loadArtifact(
                    run,
                    request.getIsAdmin(),
                    request.getArtifactId());
            return DownloadAgentArtifactResponse.newBuilder()
                    .setArtifactId(artifact.artifactId())
                    .setFilename(nvl(artifact.filename()))
                    .setContentType(nvl(artifact.contentType()))
                    .setContent(ByteString.copyFrom(artifact.content()))
                    .setSuccess(true)
                    .setErrorCode(AgentFacadeFailures.OK)
                    .setMessage("")
                    .build();
        } catch (RuntimeException error) {
            AgentFacadeFailures.Failure failure = AgentFacadeFailures.classifyOrRethrow(error);
            return DownloadAgentArtifactResponse.newBuilder()
                    .setSuccess(false)
                    .setErrorCode(failure.code())
                    .setMessage(failure.message())
                    .build();
        }
    }

    public AgentArtifactPartsMetaMessage getArtifactPartsMeta(GetAgentArtifactPartsRequest request) {
        try {
            AgentArtifactService.ArtifactContent artifact = loadContentForParts(
                    request.getArtifactId(), request.getUserId(), request.getIsAdmin());
            SnapshotPartsMeta meta = snapshotPartService.getOrBuildBytesMeta(
                    artifactPartKey(request.getArtifactId()),
                    artifact.content(),
                    request.getMaxPartSize());
            return AgentArtifactPartsMetaMessage.newBuilder()
                    .setArtifactId(artifact.artifactId())
                    .setFilename(nvl(artifact.filename()))
                    .setContentType(nvl(artifact.contentType()))
                    .setPartSize(meta.getPartSize())
                    .setTotalParts(meta.getTotalParts())
                    .setUncompressedSize(meta.getUncompressedSize())
                    .setCompressedSize(meta.getCompressedSize())
                    .setCompression(nvl(meta.getCompression()))
                    .setChecksum(nvl(meta.getChecksum()))
                    .setSuccess(true)
                    .setErrorCode(AgentFacadeFailures.OK)
                    .setMessage("")
                    .build();
        } catch (RuntimeException error) {
            AgentFacadeFailures.Failure failure = AgentFacadeFailures.classifyOrRethrow(error);
            return AgentArtifactPartsMetaMessage.newBuilder()
                    .setSuccess(false)
                    .setErrorCode(failure.code())
                    .setMessage(failure.message())
                    .build();
        }
    }

    public AgentArtifactPartMessage getArtifactPart(GetAgentArtifactPartRequest request) {
        try {
            AgentArtifactService.ArtifactContent artifact = loadContentForParts(
                    request.getArtifactId(), request.getUserId(), request.getIsAdmin());
            SnapshotPartsMeta meta = snapshotPartService.getOrBuildBytesMeta(
                    artifactPartKey(request.getArtifactId()),
                    artifact.content(),
                    request.getMaxPartSize());
            byte[] content = snapshotPartService.getBytesPart(
                    artifactPartKey(request.getArtifactId()),
                    artifact.content(),
                    request.getPartIndex(),
                    request.getMaxPartSize());
            return AgentArtifactPartMessage.newBuilder()
                    .setArtifactId(artifact.artifactId())
                    .setFilename(nvl(artifact.filename()))
                    .setContentType(nvl(artifact.contentType()))
                    .setPartIndex(request.getPartIndex())
                    .setPartSize(meta.getPartSize())
                    .setTotalParts(meta.getTotalParts())
                    .setContent(ByteString.copyFrom(content))
                    .setCompression(nvl(meta.getCompression()))
                    .setSuccess(true)
                    .setErrorCode(AgentFacadeFailures.OK)
                    .setMessage("")
                    .build();
        } catch (RuntimeException error) {
            AgentFacadeFailures.Failure failure = AgentFacadeFailures.classifyOrRethrow(error);
            return AgentArtifactPartMessage.newBuilder()
                    .setSuccess(false)
                    .setErrorCode(failure.code())
                    .setMessage(failure.message())
                    .build();
        }
    }

    /**
     * artifact 是显式按请求开启的能力。创建 Run 时把请求字段冻结进
     * ext.generate_artifacts（缺失/无法解析按 false）。未开启的 Run
     * 不得产生或暴露任何 artifact。
     */
    private void requireArtifactsEnabled(AgentRun run) {
        if (!generateArtifactsRequested(run)) {
            throw new IllegalArgumentException("artifact not found");
        }
    }

    /**
     * artifact 是显式按请求开启的能力（创建 Run 时把请求字段冻结进
     * ext.generate_artifacts，缺失/无法解析按 false）。本判定是 facade
     * 四个 artifact 入口与 LangchainRunReadService.listRuns 等列表读路径
     * 共用的单一冻结开关，关闭时任何路径都不得触发 AgentArtifactService
     * 的惰性注册。
     */
    static boolean generateArtifactsRequested(AgentRun run) {
        String ext = run == null ? null : run.getExt();
        if (ext == null || ext.isBlank()) {
            return false;
        }
        try {
            return JsonMapper.builder()
                    .build()
                    .readTree(ext)
                    .path("generate_artifacts")
                    .asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 管理员读取其他用户的 Run 时，不能再套用普通用户的 owner 条件；否则上层已经
     * 通过管理员校验的 observability 查询会在补充 artifact 时被误判为 Run 不存在。
     * 四个 artifact 入口共用这里，保证列表里返回的下载和分片链接也能按同一权限读取。
     */
    private AgentRun requireReadableRun(String runId, String userId, boolean isAdmin) {
        return isAdmin
                ? runReadService.requireReadableRunForAdmin(runId)
                : runReadService.requireReadableRun(runId, userId);
    }

    private AgentArtifactService.ArtifactContent loadContentForParts(
            String artifactId, String userId, boolean isAdmin) {
        AgentRunArtifact row = runArtifactMapper.findByArtifactId(artifactId);
        if (row != null) {
            AgentRun run = requireReadableRun(row.getRunId(), userId, isAdmin);
            requireArtifactsEnabled(run);
            byte[] content = readRunOutputBytes(row, false);
            return new AgentArtifactService.ArtifactContent(
                    nvl(row.getArtifactId()),
                    displayNameOf(row),
                    nvl(row.getContentType()),
                    content);
        }
        String runId = artifactService.extractRunId(artifactId);
        AgentRun run = requireReadableRun(runId, userId, isAdmin);
        requireArtifactsEnabled(run);
        return artifactService.loadArtifactForParts(run, isAdmin, artifactId);
    }

    private AgentArtifactMessage toRunOutputMessage(AgentRunArtifact row, String displayName) {
        OffsetDateTime producedAt = row.getProducedAt();
        AgentArtifactMessage.Builder builder = AgentArtifactMessage.newBuilder()
                .setArtifactId(nvl(row.getArtifactId()))
                .setType(nvl(row.getArtifactType()))
                .setName(nvl(displayName == null ? row.getFilename() : displayName))
                .setContentType(nvl(row.getContentType()))
                .setUrl("/api/agent/runs/" + nvl(row.getRunId())
                        + "/artifacts/" + nvl(row.getArtifactId()) + "/download")
                .setMetaJson(writeMetaJson(row))
                .setCreatedAt(producedAt == null ? "" : TIME_FORMATTER.format(producedAt))
                .setExpiresAtMillis(0L);
        if (row.getSizeBytes() != null && row.getSizeBytes() >= 0) {
            builder.setSizeBytes(row.getSizeBytes());
        }
        return builder.build();
    }

    private String displayNameOf(AgentRunArtifact row) {
        if (row == null || row.getRunId() == null) {
            return nvl(row == null ? null : row.getFilename());
        }
        Map<String, String> names = cachedDisplayNamesForRunOutput(row.getRunId());
        String mapped = names.get(row.getArtifactId());
        return mapped == null ? nvl(row.getFilename()) : mapped;
    }

    private Map<String, String> cachedDisplayNamesForRunOutput(String runId) {
        long now = System.currentTimeMillis();
        CachedRunOutputNames cached = runOutputNameCache.get(runId);
        if (cached != null && cached.expiresAtMillis() > now) {
            return cached.names();
        }
        Map<String, String> names = displayNamesForRunOutput(runArtifactMapper.listByRunId(runId));
        runOutputNameCache.put(runId, new CachedRunOutputNames(now + RUN_OUTPUT_NAME_CACHE_MS, names));
        if (runOutputNameCache.size() > 32) {
            runOutputNameCache.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= now);
        }
        return names;
    }

    /**
     * 按产生时间正序给乱码文件名编号，再按展示名去重。内部仍用原始 filename 做主键。
     */
    static Map<String, String> displayNamesForRunOutput(List<AgentRunArtifact> rows) {
        Map<String, String> byId = new HashMap<>();
        if (rows == null || rows.isEmpty()) {
            return byId;
        }
        List<AgentRunArtifact> chronological = new ArrayList<>(rows);
        chronological.sort(Comparator
                .comparing(AgentRunArtifact::getProducedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(AgentRunArtifact::getId, Comparator.nullsLast(Long::compareTo)));
        List<String> originals = new ArrayList<>(chronological.size());
        for (AgentRunArtifact row : chronological) {
            originals.add(row.getFilename());
        }
        List<String> displays = ArtifactFilenameSanitizer.assignDisplayNames(originals);
        for (int i = 0; i < chronological.size(); i++) {
            byId.put(chronological.get(i).getArtifactId(), displays.get(i));
        }
        return byId;
    }

    private byte[] readRunOutputBytes(AgentRunArtifact row, boolean enforceDownloadMaxBytes) {
        Path root = storagePaths.artifactRoot().toAbsolutePath().normalize();
        Path file = root.resolve(row.getRelativePath()).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("artifact not found");
        }
        try {
            long size = Files.size(file);
            if (enforceDownloadMaxBytes && downloadMaxBytes > 0 && size > downloadMaxBytes) {
                throw new IllegalArgumentException("artifact too large");
            }
            return Files.readAllBytes(file);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("read artifact failed", e);
        }
    }

    private static String writeMetaJson(AgentRunArtifact row) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("task_id", nvl(row.getTaskId()));
        meta.put("checksum", nvl(row.getChecksum()));
        meta.put("size_bytes", row.getSizeBytes() == null ? 0L : row.getSizeBytes());
        meta.put("source", nvl(row.getSource()));
        try {
            return JsonMapper.builder().build().writeValueAsString(meta);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private static String artifactPartKey(String artifactId) {
        return "artifact:" + nvl(artifactId);
    }

    private record CachedRunOutputNames(long expiresAtMillis, Map<String, String> names) {
    }
}
