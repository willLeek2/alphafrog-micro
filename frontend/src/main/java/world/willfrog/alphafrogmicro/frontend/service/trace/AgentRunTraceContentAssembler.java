package world.willfrog.alphafrogmicro.frontend.service.trace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把长期明细分片组装成六类内容，并按角色决定是否返回正文。
 */
public final class AgentRunTraceContentAssembler {

    public static final List<String> CONTENT_TYPES = List.of(
            "PROMPT", "REASONING", "MODEL_OUTPUT", "TOOL_PARAMS", "TOOL_OUTPUT", "RAW_HTTP");
    public static final Set<String> THINKING_TYPES = Set.of("REASONING", "RAW_HTTP");
    public static final Set<String> MODEL_KIND_TYPES = Set.of("PROMPT", "REASONING", "MODEL_OUTPUT", "RAW_HTTP");
    public static final Set<String> TOOL_KIND_TYPES = Set.of("TOOL_PARAMS", "TOOL_OUTPUT");

    public record Chunk(
            String contentType,
            int chunkNo,
            int chunkTotal,
            boolean truncated,
            String occurredAt,
            String content
    ) {
    }

    private AgentRunTraceContentAssembler() {
    }

    public static List<String> orderedTypes(Set<String> present) {
        List<String> ordered = new ArrayList<>();
        for (String type : CONTENT_TYPES) {
            if (present.contains(type)) {
                ordered.add(type);
            }
        }
        return ordered;
    }

    public static String kindOf(Set<String> present) {
        boolean model = false;
        boolean tool = false;
        for (String type : present) {
            if (MODEL_KIND_TYPES.contains(type)) {
                model = true;
            }
            if (TOOL_KIND_TYPES.contains(type)) {
                tool = true;
            }
        }
        if (model && tool) {
            return "UNKNOWN";
        }
        if (model) {
            return "MODEL";
        }
        if (tool) {
            return "TOOL";
        }
        return "UNKNOWN";
    }

    public static Map<String, Object> assemble(
            List<Chunk> chunks,
            boolean canViewTraceBodies,
            boolean includeThinking
    ) {
        Map<String, List<Chunk>> byType = new LinkedHashMap<>();
        for (String type : CONTENT_TYPES) {
            byType.put(type, new ArrayList<>());
        }
        if (chunks != null) {
            for (Chunk chunk : chunks) {
                if (chunk == null || !byType.containsKey(chunk.contentType())) {
                    continue;
                }
                byType.get(chunk.contentType()).add(chunk);
            }
        }
        Map<String, Object> contents = new LinkedHashMap<>();
        for (String type : CONTENT_TYPES) {
            contents.put(type, assembleOne(type, byType.get(type), canViewTraceBodies, includeThinking));
        }
        return contents;
    }

    private static Map<String, Object> assembleOne(
            String type,
            List<Chunk> rows,
            boolean canViewTraceBodies,
            boolean includeThinking
    ) {
        boolean truncated = false;
        for (Chunk row : rows) {
            if (row.truncated()) {
                truncated = true;
                break;
            }
        }
        Map<String, Object> item = new LinkedHashMap<>();
        if (!canViewTraceBodies) {
            item.put("content", null);
            item.put("parts", List.of());
            item.put("truncated", truncated);
            item.put("unavailableReason", "REDACTED_BY_ROLE");
            return item;
        }
        if (!includeThinking && THINKING_TYPES.contains(type)) {
            item.put("content", null);
            item.put("parts", List.of());
            item.put("truncated", truncated);
            item.put("unavailableReason", "NOT_REQUESTED");
            return item;
        }
        if (rows.isEmpty()) {
            item.put("content", null);
            item.put("parts", List.of());
            item.put("truncated", false);
            item.put("unavailableReason", "TRACE_CONTENT_UNAVAILABLE");
            return item;
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        Integer expectedTotal = null;
        boolean totalsAgree = true;
        boolean[] present = null;
        rows.sort((a, b) -> Integer.compare(a.chunkNo(), b.chunkNo()));
        for (Chunk row : rows) {
            if (expectedTotal == null) {
                expectedTotal = row.chunkTotal();
            } else if (expectedTotal != row.chunkTotal()) {
                totalsAgree = false;
            }
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("chunkNo", row.chunkNo());
            part.put("chunkTotal", row.chunkTotal());
            part.put("content", row.content());
            part.put("truncated", row.truncated());
            part.put("occurredAt", row.occurredAt());
            parts.add(part);
        }
        if (expectedTotal == null || expectedTotal < 1) {
            totalsAgree = false;
        } else {
            present = new boolean[expectedTotal];
            for (Chunk row : rows) {
                if (row.chunkNo() >= 0 && row.chunkNo() < expectedTotal) {
                    present[row.chunkNo()] = true;
                } else {
                    totalsAgree = false;
                }
            }
            for (boolean seen : present) {
                if (!seen) {
                    totalsAgree = false;
                    break;
                }
            }
        }
        item.put("parts", parts);
        item.put("truncated", truncated);
        if (!totalsAgree) {
            item.put("content", null);
            item.put("unavailableReason", "CHUNK_MISSING");
            return item;
        }
        StringBuilder joined = new StringBuilder();
        for (Chunk row : rows) {
            if (row.content() != null) {
                joined.append(row.content());
            }
        }
        item.put("content", joined.toString());
        item.put("unavailableReason", null);
        return item;
    }
}
