package world.willfrog.agent.tools.python;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import dev.langchain4j.agent.tool.Tool;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;
import world.willfrog.alphafrogmicro.sandbox.idl.AbortSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.AbortSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.BeginSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.BeginSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.DeleteSandboxFileReply;
import world.willfrog.alphafrogmicro.sandbox.idl.DeleteSandboxFileRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.FinishSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.FinishSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ListSandboxFilesReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ListSandboxFilesRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.ReadSandboxFileChunkReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ReadSandboxFileChunkRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ReplaceSandboxFileTextReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ReplaceSandboxFileTextRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileEntry;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileError;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileMatch;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxSkippedReasons;
import world.willfrog.alphafrogmicro.sandbox.idl.SearchSandboxFilesReply;
import world.willfrog.alphafrogmicro.sandbox.idl.SearchSandboxFilesRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceInfo;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceResult;
import world.willfrog.alphafrogmicro.sandbox.idl.WriteSandboxFileChunkReply;
import world.willfrog.alphafrogmicro.sandbox.idl.WriteSandboxFileChunkRequest;

/**
 * 技能形态六项受控文件工具（listFiles、readFile、writeFile、editFile、deleteFile、grepFiles）。
 *
 * <p>注入只有：沙箱网关客户端 {@link PythonSandboxService}（{@code @DubboReference}）、
 * {@link WorkspaceArchiveRestorePort}、{@link AgentRunMapper}、{@link DeploymentIdentityProvider}
 * （后三者用 {@code @Autowired(required = false)}，缺失时跳过归档恢复并记录告警）以及可选的
 * {@link AgentRunEventService}（用于追加技能文档已读事件 {@code SKILL_DOCUMENT_READ}）。
 * 不注入 {@code ToolRouter}，由 {@code ToolRouter} 单向持有本类。</p>
 *
 * <p>路径在工具层只做「相对路径按工作区根解析成 /sandbox/workspace/&lt;rel&gt;」这一条规范化，
 * 其余安全校验（非法路径、只读根、排除名单、软链接、大小上限）全部由沙箱服务侧强制。
 * 工作区类路径（/sandbox/workspace/... 或相对路径）先取工作区并触发归档恢复；只读根
 * （/sandbox/skills/...、/sandbox/input/...）不取工作区、不触发恢复，直接带运行编号调用。</p>
 */
@Component
@Slf4j
public class SandboxFileTools {

    public static final String TOOL_LIST_FILES = "listFiles";
    public static final String TOOL_READ_FILE = "readFile";
    public static final String TOOL_WRITE_FILE = "writeFile";
    public static final String TOOL_EDIT_FILE = "editFile";
    public static final String TOOL_DELETE_FILE = "deleteFile";
    public static final String TOOL_GREP_FILES = "grepFiles";

    public static final String EVENT_SKILL_DOCUMENT_READ = "SKILL_DOCUMENT_READ";

    private static final String WORKSPACE_ROOT = "/sandbox/workspace";
    private static final String SKILLS_ROOT = "/sandbox/skills";
    private static final String INPUT_ROOT = "/sandbox/input";

    private static final int CHUNK_BYTES = 1024 * 1024;
    private static final int DEFAULT_READ_LINES = 200;
    private static final int MAX_READ_LINES_LIMIT = 2000;
    private static final int MAX_READ_CHARS = 200_000;
    private static final int DEFAULT_MAX_ENTRIES = 200;
    private static final int MAX_ENTRIES_LIMIT = 2000;
    private static final int DEFAULT_MAX_MATCHES = 100;
    private static final int MAX_MATCHES_LIMIT = 500;
    /** 分块读取的最小 max_bytes：保证至少容纳一个最长 UTF-8 码点，每次至少前进一个码点。 */
    private static final int MIN_READ_CHUNK_BYTES = 4;

    @DubboReference(
            timeout = 2_100_000,
            retries = 0,
            methods = {
                    @org.apache.dubbo.config.annotation.Method(
                            name = "searchSandboxFiles", timeout = 610_000, retries = 0),
                    @org.apache.dubbo.config.annotation.Method(
                            name = "getSkillCatalogDigest", timeout = 610_000, retries = 0)
            })
    private PythonSandboxService pythonSandboxService;

    @Autowired(required = false)
    private WorkspaceArchiveRestorePort workspaceArchiveRestorePort;

    @Autowired(required = false)
    private AgentRunMapper agentRunMapper;

    @Autowired(required = false)
    private DeploymentIdentityProvider deploymentIdentityProvider;

    @Autowired(required = false)
    private AgentRunEventService agentRunEventService;

    private final ObjectMapper objectMapper;

    public SandboxFileTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------
    // 模型可见的六个工具
    // ------------------------------------------------------------------

    /** 目录列举与文件名匹配。 */
    @Tool
    public String listFiles(String path, String pattern, Boolean recursive, Integer max_entries,
                            String root, String input_root) {
        String tool = TOOL_LIST_FILES;
        String canonical = canonicalize(blankToNull(path), null);
        if (canonical == null) {
            return fail(tool, "INVALID_ARGUMENT", "路径不能为空", Map.of());
        }
        String category = categoryOf(canonical);
        WorkspaceHandle handle;
        if ("workspace".equals(category)) {
            AcquireResult acquired = acquireWorkspace(tool);
            if (acquired.failure() != null) {
                return acquired.failure();
            }
            handle = acquired.handle();
        } else {
            handle = WorkspaceHandle.readOnly(category);
        }
        try {
            ListSandboxFilesRequest.Builder request = ListSandboxFilesRequest.newBuilder()
                    .setRunId(handle.runId(tool))
                    .setPath(canonical)
                    .setPattern(nvl(pattern))
                    .setRecursive(Boolean.TRUE.equals(recursive))
                    .setMaxEntries(clampInt(max_entries, 1, MAX_ENTRIES_LIMIT, DEFAULT_MAX_ENTRIES));
            applyLocation(request::setWorkspaceId, request::setWorkspaceGeneration,
                    request::setRoot, request::setInputRoot, handle, root, input_root);
            ListSandboxFilesReply reply = pythonSandboxService.listSandboxFiles(request.build());
            if (reply == null) {
                return unavailable(tool);
            }
            if (reply.hasError()) {
                return failFromError(tool, reply.getError());
            }
            List<Map<String, Object>> entries = new ArrayList<>();
            List<String> resultPaths = new ArrayList<>();
            for (SandboxFileEntry entry : reply.getEntriesList()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", entry.getName());
                item.put("type", entry.getType());
                item.put("size", entry.getSize());
                item.put("mtime", entry.getMtime());
                item.put("path", entry.getPath());
                entries.add(item);
                resultPaths.add(entry.getPath());
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("entries", entries);
            data.put("truncated", reply.getTruncated());
            recordSkillRead(tool, canonical, resultPaths);
            return ok(tool, data);
        } catch (RuntimeException failure) {
            return sandboxCallFailure(tool, failure);
        }
    }

    /** 按行分页读取文本；单次最多返回 20 万字符，超出部分通过 next_offset / next_byte_offset 续读。 */
    @Tool
    public String readFile(String path, Integer offset, Integer byteOffset, Integer limit,
                           String root, String input_root) {
        String tool = TOOL_READ_FILE;
        String canonical = canonicalize(blankToNull(path), null);
        if (canonical == null) {
            return fail(tool, "INVALID_ARGUMENT", "路径不能为空", Map.of());
        }
        String category = categoryOf(canonical);
        WorkspaceHandle handle;
        if ("workspace".equals(category)) {
            AcquireResult acquired = acquireWorkspace(tool);
            if (acquired.failure() != null) {
                return acquired.failure();
            }
            handle = acquired.handle();
        } else {
            handle = WorkspaceHandle.readOnly(category);
        }
        int startLine = offset == null ? 1 : offset;
        int startByteOffset = byteOffset == null ? 0 : byteOffset;
        int lineLimit = clampInt(limit, 1, MAX_READ_LINES_LIMIT, DEFAULT_READ_LINES);
        int currentLine = startLine;
        int currentByteOffset = startByteOffset;
        int linesRead = 0;
        StringBuilder text = new StringBuilder();
        boolean eof = false;
        boolean lineTruncated = false;
        boolean truncatedByBytes = false;
        int totalLines = 0;
        long totalBytes = 0;
        try {
            while (linesRead < lineLimit) {
                int remainingChars = MAX_READ_CHARS - text.length();
                if (remainingChars < MIN_READ_CHUNK_BYTES) {
                    break;
                }
                int maxLines = Math.min(lineLimit - linesRead, MAX_READ_LINES_LIMIT);
                int maxBytes = Math.min(CHUNK_BYTES, remainingChars);
                ReadSandboxFileChunkRequest.Builder request = ReadSandboxFileChunkRequest.newBuilder()
                        .setRunId(handle.runId(tool))
                        .setPath(canonical)
                        .setStartLine(currentLine)
                        .setStartByteOffset(currentByteOffset)
                        .setMaxLines(maxLines)
                        .setMaxBytes(maxBytes);
                applyLocation(request::setWorkspaceId, request::setWorkspaceGeneration,
                        request::setRoot, request::setInputRoot, handle, root, input_root);
                ReadSandboxFileChunkReply reply = pythonSandboxService.readSandboxFileChunk(request.build());
                if (reply == null) {
                    return unavailable(tool);
                }
                if (reply.hasError()) {
                    return failFromError(tool, reply.getError());
                }
                text.append(reply.getText());
                linesRead += Math.max(0, reply.getLineCount());
                totalLines = reply.getTotalLines();
                totalBytes = reply.getTotalBytes();
                currentLine = reply.getNextLine();
                currentByteOffset = reply.getNextByteOffset();
                truncatedByBytes = truncatedByBytes || reply.getTruncatedByBytes();
                if (reply.getLineTruncated()) {
                    lineTruncated = true;
                    eof = false;
                    break;
                }
                if (reply.getEof()) {
                    eof = true;
                    break;
                }
                if (reply.getLineCount() <= 0 && reply.getText().isEmpty()) {
                    // 没有任何进展时停止，避免异常回复导致死循环。
                    break;
                }
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("text", text.toString());
            data.put("offset", startLine);
            data.put("line_count", linesRead);
            data.put("total_lines", totalLines);
            data.put("next_offset", currentLine);
            data.put("next_byte_offset", currentByteOffset);
            data.put("truncated", !eof);
            data.put("line_truncated", lineTruncated);
            data.put("size_bytes", totalBytes);
            data.put("remaining_lines", Math.max(0, totalLines - Math.max(0, currentLine - 1)));
            recordSkillRead(tool, canonical, List.of());
            return ok(tool, data);
        } catch (RuntimeException failure) {
            return sandboxCallFailure(tool, failure);
        }
    }

    /** 新建或覆盖写入文本（分块上传）。 */
    @Tool
    public String writeFile(String path, String content, String root, String input_root) {
        String tool = TOOL_WRITE_FILE;
        String canonical = canonicalize(blankToNull(path), null);
        if (canonical == null) {
            return fail(tool, "INVALID_ARGUMENT", "路径不能为空", Map.of());
        }
        String category = categoryOf(canonical);
        WorkspaceHandle handle;
        if ("workspace".equals(category)) {
            AcquireResult acquired = acquireWorkspace(tool);
            if (acquired.failure() != null) {
                return acquired.failure();
            }
            handle = acquired.handle();
        } else {
            handle = WorkspaceHandle.readOnly(category);
        }
        byte[] bytes = nvl(content).getBytes(StandardCharsets.UTF_8);
        return writeBytesToSandbox(tool, canonical, handle, bytes, root, input_root);
    }

    /**
     * 宿主机侧直接写入工作区文件字节（统一业务数据入口使用）。
     * 总是写入 {@code /sandbox/workspace/<fileName>}，其余流程与 writeFile 相同。
     */
    public String writeWorkspaceFileBytes(String tool, String fileName, byte[] bytes) {
        String toolName = blankToNull(tool) == null ? "queryBusinessData" : tool;
        String name = fileName == null ? "" : fileName.trim();
        if (name.isEmpty()) {
            return fail(toolName, "INVALID_ARGUMENT", "路径不能为空", Map.of());
        }
        String canonical = WORKSPACE_ROOT + "/" + name;
        AcquireResult acquired = acquireWorkspace(toolName);
        if (acquired.failure() != null) {
            return acquired.failure();
        }
        byte[] safeBytes = bytes == null ? new byte[0] : bytes;
        return writeBytesToSandbox(toolName, canonical, acquired.handle(), safeBytes, null, null);
    }

    /** 上传字节到指定路径：Begin → Chunk（每块不超过 1 MiB）→ Finish，失败时 Abort。 */
    private String writeBytesToSandbox(String tool, String canonical, WorkspaceHandle handle,
                                       byte[] bytes, String root, String input_root) {
        String sha256 = sha256Hex(bytes);
        String uploadId = null;
        try {
            BeginSandboxFileWriteRequest.Builder begin = BeginSandboxFileWriteRequest.newBuilder()
                    .setRunId(handle.runId(tool))
                    .setPath(canonical)
                    .setTotalSize(bytes.length)
                    .setExpectedSha256(sha256);
            applyLocation(begin::setWorkspaceId, begin::setWorkspaceGeneration,
                    begin::setRoot, begin::setInputRoot, handle, root, input_root);
            BeginSandboxFileWriteReply beginReply = pythonSandboxService.beginSandboxFileWrite(begin.build());
            if (beginReply == null) {
                return unavailable(tool);
            }
            if (beginReply.hasError()) {
                return failFromError(tool, beginReply.getError());
            }
            uploadId = beginReply.getUploadId();
            if (uploadId == null || uploadId.isBlank()) {
                return unavailable(tool);
            }
            int offset = 0;
            while (offset < bytes.length) {
                int length = Math.min(CHUNK_BYTES, bytes.length - offset);
                WriteSandboxFileChunkRequest chunk = WriteSandboxFileChunkRequest.newBuilder()
                        .setUploadId(uploadId)
                        .setOffset(offset)
                        .setData(ByteString.copyFrom(bytes, offset, length))
                        .build();
                WriteSandboxFileChunkReply chunkReply = pythonSandboxService.writeSandboxFileChunk(chunk);
                if (chunkReply == null) {
                    abortQuietly(uploadId);
                    return unavailable(tool);
                }
                if (chunkReply.hasError()) {
                    abortQuietly(uploadId);
                    return failFromError(tool, chunkReply.getError());
                }
                offset += length;
            }
            FinishSandboxFileWriteReply finishReply = pythonSandboxService.finishSandboxFileWrite(
                    FinishSandboxFileWriteRequest.newBuilder()
                            .setUploadId(uploadId)
                            .setSha256(sha256)
                            .build());
            if (finishReply == null) {
                abortQuietly(uploadId);
                return unavailable(tool);
            }
            if (finishReply.hasError()) {
                return failFromError(tool, finishReply.getError());
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", finishReply.getPath().isBlank() ? canonical : finishReply.getPath());
            data.put("size_bytes", finishReply.getSizeBytes());
            data.put("created", finishReply.getCreated());
            return ok(tool, data);
        } catch (RuntimeException failure) {
            if (uploadId != null) {
                abortQuietly(uploadId);
            }
            return sandboxCallFailure(tool, failure);
        }
    }

    /** 局部精确替换。 */
    @Tool
    public String editFile(String path, String old_text, String new_text, Integer expected_replacements,
                           String root, String input_root) {
        String tool = TOOL_EDIT_FILE;
        String canonical = canonicalize(blankToNull(path), null);
        if (canonical == null) {
            return fail(tool, "INVALID_ARGUMENT", "路径不能为空", Map.of());
        }
        String category = categoryOf(canonical);
        WorkspaceHandle handle;
        if ("workspace".equals(category)) {
            AcquireResult acquired = acquireWorkspace(tool);
            if (acquired.failure() != null) {
                return acquired.failure();
            }
            handle = acquired.handle();
        } else {
            handle = WorkspaceHandle.readOnly(category);
        }
        try {
            int expected = expected_replacements == null ? 1 : expected_replacements;
            ReplaceSandboxFileTextRequest.Builder request = ReplaceSandboxFileTextRequest.newBuilder()
                    .setRunId(handle.runId(tool))
                    .setPath(canonical)
                    .setOldText(nvl(old_text))
                    .setNewText(nvl(new_text))
                    .setExpectedReplacements(expected);
            applyLocation(request::setWorkspaceId, request::setWorkspaceGeneration,
                    request::setRoot, request::setInputRoot, handle, root, input_root);
            ReplaceSandboxFileTextReply reply = pythonSandboxService.replaceSandboxFileText(request.build());
            if (reply == null) {
                return unavailable(tool);
            }
            if (reply.hasError()) {
                return failFromError(tool, reply.getError());
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("replacements", reply.getReplacements());
            data.put("size_bytes", reply.getSizeBytes());
            return ok(tool, data);
        } catch (RuntimeException failure) {
            return sandboxCallFailure(tool, failure);
        }
    }

    /** 删除工作区文件；不存在也幂等成功。 */
    @Tool
    public String deleteFile(String path, String root, String input_root) {
        String tool = TOOL_DELETE_FILE;
        String canonical = canonicalize(blankToNull(path), null);
        if (canonical == null) {
            return fail(tool, "INVALID_ARGUMENT", "路径不能为空", Map.of());
        }
        String category = categoryOf(canonical);
        WorkspaceHandle handle;
        if ("workspace".equals(category)) {
            AcquireResult acquired = acquireWorkspace(tool);
            if (acquired.failure() != null) {
                return acquired.failure();
            }
            handle = acquired.handle();
        } else {
            handle = WorkspaceHandle.readOnly(category);
        }
        try {
            DeleteSandboxFileRequest.Builder request = DeleteSandboxFileRequest.newBuilder()
                    .setRunId(handle.runId(tool))
                    .setPath(canonical);
            applyLocation(request::setWorkspaceId, request::setWorkspaceGeneration,
                    request::setRoot, request::setInputRoot, handle, root, input_root);
            DeleteSandboxFileReply reply = pythonSandboxService.deleteSandboxFile(request.build());
            if (reply == null) {
                return unavailable(tool);
            }
            if (reply.hasError()) {
                return failFromError(tool, reply.getError());
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("deleted", reply.getDeleted());
            data.put("path", reply.getPath().isBlank() ? canonical : reply.getPath());
            return ok(tool, data);
        } catch (RuntimeException failure) {
            return sandboxCallFailure(tool, failure);
        }
    }

    /** 文本内容检索。 */
    @Tool
    public String grepFiles(String path, String query, Boolean regex, Boolean case_sensitive,
                            Integer max_matches, String root, String input_root) {
        String tool = TOOL_GREP_FILES;
        String canonical = canonicalize(blankToNull(path), WORKSPACE_ROOT);
        String category = categoryOf(canonical);
        WorkspaceHandle handle;
        if ("workspace".equals(category)) {
            AcquireResult acquired = acquireWorkspace(tool);
            if (acquired.failure() != null) {
                return acquired.failure();
            }
            handle = acquired.handle();
        } else {
            handle = WorkspaceHandle.readOnly(category);
        }
        try {
            SearchSandboxFilesRequest.Builder request = SearchSandboxFilesRequest.newBuilder()
                    .setRunId(handle.runId(tool))
                    .setPath(canonical)
                    .setPattern(nvl(query))
                    .setRegex(Boolean.TRUE.equals(regex))
                    .setMaxMatches(clampInt(max_matches, 1, MAX_MATCHES_LIMIT, DEFAULT_MAX_MATCHES));
            if (case_sensitive != null) {
                request.setCaseSensitive(case_sensitive);
            }
            applyLocation(request::setWorkspaceId, request::setWorkspaceGeneration,
                    request::setRoot, request::setInputRoot, handle, root, input_root);
            SearchSandboxFilesReply reply = pythonSandboxService.searchSandboxFiles(request.build());
            if (reply == null) {
                return unavailable(tool);
            }
            if (reply.hasError()) {
                return failFromError(tool, reply.getError());
            }
            List<Map<String, Object>> matches = new ArrayList<>();
            List<String> resultPaths = new ArrayList<>();
            for (SandboxFileMatch match : reply.getMatchesList()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("path", match.getPath());
                item.put("line_number", match.getLineNumber());
                item.put("line_text", match.getLineText());
                matches.add(item);
                resultPaths.add(match.getPath());
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("matches", matches);
            data.put("match_count", reply.getMatchCount());
            data.put("truncated", reply.getTruncated());
            data.put("skipped_files", reply.getSkippedFiles());
            if (reply.hasSkippedReasons()) {
                SandboxSkippedReasons reasons = reply.getSkippedReasons();
                Map<String, Object> reasonMap = new LinkedHashMap<>();
                reasonMap.put("binary", reasons.getBinary());
                reasonMap.put("too_large", reasons.getTooLarge());
                reasonMap.put("symlink", reasons.getSymlink());
                reasonMap.put("special", reasons.getSpecial());
                data.put("skipped_reasons", reasonMap);
            }
            recordSkillRead(tool, canonical, resultPaths);
            return ok(tool, data);
        } catch (RuntimeException failure) {
            return sandboxCallFailure(tool, failure);
        }
    }

    // ------------------------------------------------------------------
    // 工作区获取与归档恢复
    // ------------------------------------------------------------------

    private AcquireResult acquireWorkspace(String tool) {
        String runId = AgentContext.getRunId();
        if (pythonSandboxService == null) {
            return AcquireResult.failure(fail(tool, "WORKSPACE_ACQUIRE_UNAVAILABLE",
                    "文件工具暂时不可用，请稍后重试", Map.of("retryable", true)));
        }
        if (runId == null || runId.isBlank()) {
            return AcquireResult.failure(fail(tool, "WORKSPACE_ACQUIRE_UNAVAILABLE",
                    "当前运行缺少运行编号，无法访问工作区", Map.of("retryable", false)));
        }
        AcquireWorkspaceResponse acquired;
        try {
            acquired = pythonSandboxService.acquireWorkspace(
                    AcquireWorkspaceRequest.newBuilder().setRunId(runId).build());
        } catch (RuntimeException failure) {
            log.warn("文件工具获取工作区失败: tool={}, runId={}, error={}", tool, runId, failure.getMessage());
            return AcquireResult.failure(fail(tool, "WORKSPACE_ACQUIRE_UNAVAILABLE",
                    "获取工作区暂时失败，请稍后重试", Map.of("retryable", true)));
        }
        if (acquired == null || acquired.hasErrorDetail()
                || !acquired.getError().isBlank()
                || acquired.hasWorkspace() == acquired.hasWorkspaceResult()) {
            return AcquireResult.failure(fail(tool, "WORKSPACE_ACQUIRE_UNAVAILABLE",
                    "获取工作区暂时失败，请稍后重试", Map.of("retryable", true)));
        }
        if (acquired.hasWorkspaceResult()) {
            WorkspaceResult result = acquired.getWorkspaceResult();
            if (result == WorkspaceResult.WORKSPACE_RESULT_UNSPECIFIED
                    || result == WorkspaceResult.UNRECOGNIZED) {
                return AcquireResult.failure(fail(tool, "WORKSPACE_ACQUIRE_UNAVAILABLE",
                        "工作区获取返回未知状态",
                        Map.of("original_result", result.name())));
            }
            String code = switch (result) {
                case WORKSPACE_DIRTY -> "WORKSPACE_DIRTY";
                case WORKSPACE_NOT_FOUND -> "WORKSPACE_NOT_FOUND";
                case WORKSPACE_OWNERSHIP_MISMATCH -> "WORKSPACE_OWNERSHIP_MISMATCH";
                case WORKSPACE_DELETED -> "WORKSPACE_DELETED";
                case WORKSPACE_DELETING -> "WORKSPACE_DELETING";
                case WORKSPACE_IDENTITY_CONFLICT -> "WORKSPACE_IDENTITY_CONFLICT";
                case WORKSPACE_UNSUPPORTED -> "WORKSPACE_UNSUPPORTED";
                case WORKSPACE_RUN_INELIGIBLE -> "WORKSPACE_RUN_INELIGIBLE";
                default -> "WORKSPACE_ACQUIRE_UNAVAILABLE";
            };
            String message = switch (result) {
                case WORKSPACE_DIRTY -> "工作区处于 dirty 状态，暂时不能使用";
                case WORKSPACE_NOT_FOUND -> "工作区不存在";
                case WORKSPACE_OWNERSHIP_MISMATCH -> "工作区归属与当前运行不符";
                case WORKSPACE_DELETED -> "工作区已删除";
                case WORKSPACE_DELETING -> "工作区正在删除或已封存";
                case WORKSPACE_IDENTITY_CONFLICT -> "工作区身份（代际）冲突";
                case WORKSPACE_UNSUPPORTED -> "当前部署未启用持久工作区";
                case WORKSPACE_RUN_INELIGIBLE -> "当前运行不符合持久工作区使用条件";
                default -> "工作区获取返回未知状态";
            };
            return AcquireResult.failure(fail(tool, code, message, Map.of("original_result", result.name())));
        }
        WorkspaceInfo workspace = acquired.getWorkspace();
        if (!runId.equals(workspace.getOwnedByRunId())
                || workspace.getWorkspaceId().isBlank()
                || workspace.getWorkspaceGeneration().isBlank()) {
            return AcquireResult.failure(fail(tool, "WORKSPACE_IDENTITY_CONFLICT",
                    "工作区身份与当前运行不符", Map.of()));
        }
        String status = workspace.getStatus();
        if (!"active".equals(status)) {
            String code;
            String message;
            switch (status) {
                case "dirty" -> {
                    code = "WORKSPACE_DIRTY";
                    message = "工作区处于 dirty 状态，暂时不能使用";
                }
                case "deleting" -> {
                    code = "WORKSPACE_DELETING";
                    message = "工作区正在删除或已封存";
                }
                case "deleted" -> {
                    code = "WORKSPACE_DELETED";
                    message = "工作区已删除";
                }
                default -> {
                    code = "WORKSPACE_ACQUIRE_UNAVAILABLE";
                    message = "工作区当前状态不可用：" + nvl(status);
                }
            }
            return AcquireResult.failure(fail(tool, code, message, Map.of()));
        }
        restoreWorkspaceIfNeeded(tool, runId, workspace.getWorkspaceId(), workspace.getWorkspaceGeneration());
        return AcquireResult.success(new WorkspaceHandle(runId, workspace.getWorkspaceId(),
                workspace.getWorkspaceGeneration(), "workspace"));
    }

    /** 归档恢复：三个依赖齐全时按基线方式调用；任一缺失时记录告警并跳过，不阻断文件操作。 */
    private void restoreWorkspaceIfNeeded(String tool, String runId, String workspaceId, String workspaceGeneration) {
        if (workspaceArchiveRestorePort == null || agentRunMapper == null || deploymentIdentityProvider == null) {
            List<String> missing = new ArrayList<>();
            if (workspaceArchiveRestorePort == null) {
                missing.add("WorkspaceArchiveRestorePort");
            }
            if (agentRunMapper == null) {
                missing.add("AgentRunMapper");
            }
            if (deploymentIdentityProvider == null) {
                missing.add("DeploymentIdentityProvider");
            }
            log.warn("文件工具跳过归档恢复，缺少依赖: tool={}, runId={}, missing={}", tool, runId, missing);
            return;
        }
        DeploymentIdentity identity = deploymentIdentityProvider.current();
        AgentRun currentRun = agentRunMapper.findByIdForDeployment(
                runId, identity.deploymentId(), identity.laneTag());
        if (currentRun == null) {
            log.warn("文件工具跳过归档恢复，当前运行查不到: tool={}, runId={}", tool, runId);
            return;
        }
        workspaceArchiveRestorePort.restoreIfNeeded(currentRun, workspaceId, workspaceGeneration);
    }

    // ------------------------------------------------------------------
    // 路径分类与位置字段
    // ------------------------------------------------------------------

    /** 相对路径按工作区根解析成规范模型可见路径；空路径在给定默认值时取默认值，否则返回 null。 */
    static String canonicalize(String rawPath, String defaultPath) {
        String value = rawPath == null ? "" : rawPath.trim();
        if (value.isEmpty()) {
            return defaultPath;
        }
        if (value.startsWith("/")) {
            return value;
        }
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return WORKSPACE_ROOT + "/" + value;
    }

    static String categoryOf(String canonicalPath) {
        if (canonicalPath == null || canonicalPath.isEmpty()) {
            return "other";
        }
        if (canonicalPath.equals(WORKSPACE_ROOT) || canonicalPath.startsWith(WORKSPACE_ROOT + "/")) {
            return "workspace";
        }
        if (canonicalPath.equals(SKILLS_ROOT) || canonicalPath.startsWith(SKILLS_ROOT + "/")) {
            return "skills";
        }
        if (canonicalPath.equals(INPUT_ROOT) || canonicalPath.startsWith(INPUT_ROOT + "/")) {
            return "input";
        }
        return "other";
    }

    private void applyLocation(java.util.function.Consumer<String> workspaceIdSetter,
                               java.util.function.Consumer<String> workspaceGenerationSetter,
                               java.util.function.Consumer<String> rootSetter,
                               java.util.function.Consumer<String> inputRootSetter,
                               WorkspaceHandle handle, String root, String input_root) {
        if (handle.workspaceId() != null && !handle.workspaceId().isBlank()) {
            workspaceIdSetter.accept(handle.workspaceId());
        }
        if (handle.workspaceGeneration() != null && !handle.workspaceGeneration().isBlank()) {
            workspaceGenerationSetter.accept(handle.workspaceGeneration());
        }
        if (root != null && !root.isBlank()) {
            rootSetter.accept(root);
        }
        if (input_root != null && !input_root.isBlank()) {
            inputRootSetter.accept(input_root);
        }
    }

    // ------------------------------------------------------------------
    // 事件与响应辅助
    // ------------------------------------------------------------------

    /** 技能根访问成功后追加技能文档已读事件；失败只记日志，不影响工具结果。 */
    private void recordSkillRead(String tool, String canonicalPath, List<String> resultPaths) {
        if (agentRunEventService == null) {
            return;
        }
        String runId = AgentContext.getRunId();
        String userId = AgentContext.getUserId();
        if (runId == null || runId.isBlank() || userId == null || userId.isBlank()) {
            return;
        }
        Map<String, String> skillPaths = new LinkedHashMap<>();
        String skill = skillOf(canonicalPath);
        if (skill != null) {
            skillPaths.put(skill, canonicalPath);
        }
        if (resultPaths != null) {
            for (String resultPath : resultPaths) {
                String resultSkill = skillOf(resultPath);
                if (resultSkill != null) {
                    skillPaths.putIfAbsent(resultSkill, resultPath);
                }
            }
        }
        for (Map.Entry<String, String> entry : skillPaths.entrySet()) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("skill", entry.getKey());
                payload.put("path", entry.getValue());
                payload.put("tool", tool);
                String dedupeKey = "skill-document-read:" + tool + ":" + entry.getValue();
                agentRunEventService.appendOnce(runId, userId, EVENT_SKILL_DOCUMENT_READ, dedupeKey, payload);
            } catch (RuntimeException failure) {
                log.warn("追加技能文档已读事件失败: runId={}, tool={}, path={}, error={}",
                        runId, tool, entry.getValue(), failure.getMessage());
            }
        }
    }

    /** 路径位于 /sandbox/skills/&lt;skill&gt;/... 时返回 skill 第一段，否则返回 null。 */
    static String skillOf(String path) {
        if (path == null || !path.startsWith(SKILLS_ROOT + "/")) {
            return null;
        }
        String rest = path.substring((SKILLS_ROOT + "/").length());
        if (rest.isEmpty()) {
            return null;
        }
        int slash = rest.indexOf('/');
        String skill = slash < 0 ? rest : rest.substring(0, slash);
        return skill.isBlank() ? null : skill;
    }

    private void abortQuietly(String uploadId) {
        if (pythonSandboxService == null || uploadId == null || uploadId.isBlank()) {
            return;
        }
        try {
            AbortSandboxFileWriteReply ignored = pythonSandboxService.abortSandboxFileWrite(
                    AbortSandboxFileWriteRequest.newBuilder().setUploadId(uploadId).build());
        } catch (RuntimeException failure) {
            log.warn("放弃文件上传失败（可重试）: uploadId={}, error={}", uploadId, failure.getMessage());
        }
    }

    private String ok(String tool, Map<String, Object> data) {
        return SandboxJobResponses.ok(objectMapper, tool, data);
    }

    private String fail(String tool, String code, String message, Map<String, Object> details) {
        ToolFailureCategory category = null;
        if ("WORKSPACE_ACQUIRE_UNAVAILABLE".equals(code)) {
            category = ToolFailureCategory.UPSTREAM_OR_SYSTEM;
        } else if ("WORKSPACE_BUSY".equals(code)) {
            category = ToolFailureCategory.RATE_LIMITED_OR_CAPACITY;
        } else if ("INVALID_ARGUMENT".equals(code)) {
            category = ToolFailureCategory.INVALID_ARGUMENT;
        }
        return SandboxJobResponses.fail(objectMapper, tool, code, message, details, category);
    }

    private String failFromError(String tool, SandboxFileError error) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("retryable", error.getRetryable());
        String code = error.getCode().isBlank() ? "SANDBOX_FILE_ERROR" : error.getCode();
        ToolFailureCategory category = "WORKSPACE_BUSY".equals(code)
                ? ToolFailureCategory.RATE_LIMITED_OR_CAPACITY
                : null;
        return SandboxJobResponses.fail(objectMapper, tool, code, error.getMessage(), details, category);
    }

    private String unavailable(String tool) {
        return fail(tool, "SANDBOX_UNAVAILABLE", "沙箱文件服务暂时不可用，请稍后重试",
                Map.of("retryable", true));
    }

    private String sandboxCallFailure(String tool, RuntimeException failure) {
        log.warn("调用沙箱文件接口异常: tool={}, error={}", tool, failure.getMessage());
        return fail(tool, "SANDBOX_UNAVAILABLE", "沙箱文件服务暂时不可用，请稍后重试",
                Map.of("retryable", true));
    }

    private static int clampInt(Integer value, int min, int max, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        int v = value;
        if (v < min) {
            return min;
        }
        return Math.min(v, max);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception failure) {
            throw new IllegalStateException("SHA-256 不可用", failure);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private record WorkspaceHandle(String runId, String workspaceId, String workspaceGeneration, String category) {
        static WorkspaceHandle readOnly(String category) {
            return new WorkspaceHandle(null, null, null, category);
        }

        String runId(String tool) {
            if (runId != null && !runId.isBlank()) {
                return runId;
            }
            String current = AgentContext.getRunId();
            return current == null ? "" : current;
        }
    }

    private record AcquireResult(WorkspaceHandle handle, String failure) {
        static AcquireResult success(WorkspaceHandle handle) {
            return new AcquireResult(handle, null);
        }

        static AcquireResult failure(String failure) {
            return new AcquireResult(null, failure);
        }
    }
}
