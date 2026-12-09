package world.willfrog.agent.tools.dataset;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.agent.tools.prompt.ProducerPromptTexts;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import com.google.protobuf.ByteString;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.ToolDescriptionTexts;
import world.willfrog.agent.tools.datafrog.DataFrogObjectClient;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.datafrog.idl.DataObjectCard;
import world.willfrog.datafrog.idl.GenMethod;
import world.willfrog.datafrog.idl.RegisterDataObjectRequest;
import world.willfrog.datafrog.idl.RegisterDataObjectResponse;
import world.willfrog.datafrog.idl.SourceType;
import world.willfrog.datafrog.idl.Visibility;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把运行内 dataset 提升为 DataFrog 平台数据对象的工具。
 *
 * <p>必填参数三个：表格标识、名称、说明。请求固定填写来源用户、可见范围私有、生成方式智能体。
 * 表格标识接受原始 {@code dataset_id} 或 run 级整数编号。
 */
@Component
@Slf4j
public class PromoteDatasetTool {

    static final String MISSING_TABLE_ID_HINT = "table id must not be blank";
    static final String LOOKUP_FAILED_HINT = "no run-level dataset matches this table id";
    static final String ALREADY_PLATFORM_OBJECT_HINT =
            "this dataset is already a platform object; reference its ds_ id directly";

    /** 权威说明文件入口（prompts/tools/descriptions/promoteDatasetToPlatform.txt）。 */
    public static String loadToolDescription() {
        return ToolDescriptionTexts.require("promoteDatasetToPlatform");
    }

    private final ObjectMapper objectMapper;

    /** 可选注入（required=false），便于纯单元测试启动。 */
    @Autowired(required = false)
    private AgentRunDatasetRegistry agentRunDatasetRegistry;

    /** 可选注入：DataFrog 平台数据对象消费端。 */
    @Autowired(required = false)
    private DataFrogObjectClient dataFrogObjectClient;

    @Autowired
    public PromoteDatasetTool(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 暴露给单测 / 同包注入。 */
    void setAgentRunDatasetRegistry(AgentRunDatasetRegistry registry) {
        this.agentRunDatasetRegistry = registry;
    }

    void setDataFrogObjectClient(DataFrogObjectClient client) {
        this.dataFrogObjectClient = client;
    }

    /**
     * 把当前 run 的一个 dataset 提升为平台数据对象（直接登记，无审核分支）。
     *
     * @param dataset_id  当前 Run 的表格标识，接受原始 dataset_id 或 run 级编号
     * @param name        平台对象名称
     * @param description 平台对象描述（必填，非空）
     */
    @Tool
    public String promoteDatasetToPlatform(
            @P(value = "当前 Run 的表格标识，接受原始 dataset_id 或 run 级编号", required = true) String dataset_id,
            @P(value = "平台对象名称", required = true) String name,
            @P(value = "平台对象描述（必填，非空）", required = true) String description
    ) {
        return promoteDatasetToPlatformPrompt(dataset_id, name, description).text();
    }

    public PromptText promoteDatasetToPlatformPrompt(String dataset_id, String name, String description) {
        try {
            String runId = AgentContext.getRunId();
            String userId = AgentContext.getUserId();
            if (runId == null || runId.isBlank() || agentRunDatasetRegistry == null) {
                return fail("RUN_LEVEL_IDS_UNAVAILABLE",
                        "promoteDatasetToPlatform requires an active run and AgentRunDatasetRegistry",
                        Map.of("runId", nvl(runId)));
            }
            if (userId == null || userId.isBlank()) {
                return fail("USER_CONTEXT_UNAVAILABLE",
                        "promoteDatasetToPlatform requires the current user context",
                        Map.of());
            }
            String tableId = dataset_id == null ? "" : dataset_id.trim();
            if (tableId.isEmpty()) {
                return fail("INVALID_DATASET_ID", MISSING_TABLE_ID_HINT, Map.of("dataset_id", ""));
            }
            String safeName = name == null ? "" : name.trim();
            if (safeName.isEmpty()) {
                return fail("INVALID_NAME", "name must not be blank", Map.of());
            }
            String safeDescription = description == null ? "" : description.trim();
            if (safeDescription.isEmpty()) {
                return fail("INVALID_DESCRIPTION", "description must not be blank", Map.of());
            }

            RunLevelIdResolver.FlexibleIdResolution flex = RunLevelIdResolver.resolveFlexibleIds(
                    RunLevelIdResolver.parseIds(tableId), agentRunDatasetRegistry, runId, "dataset", false);
            if (flex.resolved().size() != 1 || !flex.illegal().isEmpty()
                    || !flex.unmountedPlatformObjectIds().isEmpty()) {
                List<Integer> legalNumbers = agentRunDatasetRegistry.listDatasetNumbers(runId);
                return fail("INVALID_DATASET_ID", LOOKUP_FAILED_HINT,
                        Map.of("dataset_id", tableId, "legal_dataset_numbers", legalNumbers));
            }
            AgentRunDatasetEntry entry = flex.resolved().get(0);
            if (entry.isPlatformObject()) {
                return fail("PLATFORM_OBJECT_SELF_PROMOTE", ALREADY_PLATFORM_OBJECT_HINT,
                        Map.of("dataset_id", tableId, "platform_object_id", entry.originalId()));
            }

            byte[] csvBytes;
            try {
                csvBytes = Files.readAllBytes(Paths.get(entry.persistedPath()));
            } catch (Exception readFailure) {
                return fail("DATASET_FILE_UNREADABLE",
                        "cannot read the dataset file behind this table id: "
                                + readFailure.getMessage(),
                        Map.of("dataset_id", tableId));
            }
            if (csvBytes.length == 0) {
                return fail("EMPTY_DATASET",
                        "the dataset file is empty; nothing to promote",
                        Map.of("dataset_id", tableId));
            }

            if (dataFrogObjectClient == null) {
                return fail("PLATFORM_OBJECT_CHANNEL_UNAVAILABLE",
                        "Platform object channel is not wired; promotion is unavailable in this deployment",
                        Map.of());
            }

            DataObjectCard existing = dataFrogObjectClient.listMyDataObjects(userId).stream()
                    .filter(candidate -> safeName.equals(candidate.getName()))
                    .findFirst()
                    .orElse(null);
            if (existing != null) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("platform_object_id", existing.getId());
                data.put("name", existing.getName());
                data.put("version", existing.getCurrentVersion());
                data.put("row_count", existing.getRowCount());
                data.put("dataset_number", entry.number());
                data.put("note", "同名平台对象已存在，直接返回已有卡片，未重复登记");
                return ok(data);
            }

            RegisterDataObjectRequest request = RegisterDataObjectRequest.newBuilder()
                    .setName(safeName)
                    .setDescription(safeDescription)
                    .setSourceType(SourceType.USER)
                    .setOwner(userId)
                    .setVisibility(Visibility.PRIVATE)
                    .setGenMethod(GenMethod.AGENT)
                    .setCsvContent(ByteString.copyFrom(csvBytes))
                    .build();
            RegisterDataObjectResponse response = dataFrogObjectClient.registerDataObject(request);
            if (response.getResult() == null || !response.getResult().getOk()) {
                String code = response.getResult() == null
                        ? "NULL_RESULT" : response.getResult().getCode().name();
                String message = response.getResult() == null
                        ? "" : response.getResult().getMessage();
                return fail("PLATFORM_REGISTER_REJECTED",
                        "DataFrog rejected the registration: code=" + code + " message=" + message,
                        Map.of("code", code, "message", nvl(message)));
            }

            DataObjectCard card = response.getCard();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("platform_object_id", card.getId());
            data.put("name", card.getName());
            data.put("version", card.getCurrentVersion());
            data.put("row_count", card.getRowCount());
            data.put("dataset_number", entry.number());
            data.put("note", "对象已登记为当前用户私有平台对象（不走审核）");
            return ok(data);
        } catch (Exception e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            log.error("promoteDatasetToPlatform failed", e);
            return fail("TOOL_ERROR", "promoteDatasetToPlatform invocation error",
                    Map.of("message", nvl(e.getMessage())));
        }
    }

    private PromptText ok(Map<String, Object> data) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("tool", "promoteDatasetToPlatform");
        payload.put("data", data == null ? Map.of() : data);
        payload.put("error", null);
        return writeJson(payload);
    }

    private PromptText fail(String code, Object message, Map<String, Object> details) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", false);
        payload.put("tool", "promoteDatasetToPlatform");
        payload.put("data", Map.of());
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", nvl(code));
        err.put("message", message == null ? "" : message);
        err.put("details", details == null ? Map.of() : details);
        payload.put("error", err);
        return writeJson(payload);
    }

    private PromptText writeJson(Object payload) {
        try {
            return ProducerPromptTexts.json(objectMapper, payload);
        } catch (Exception e) {
            ModelSendBlocks.rethrowIfBlocked(e);
            return PromptText.runtimeData("{\"ok\":false,\"tool\":\"promoteDatasetToPlatform\",\"error\":{\"code\":\"JSON_SERIALIZE_ERROR\",\"message\":\""
                    + escapeJson(nvl(e.getMessage())) + "\"}}");
        }
    }

    private String nvl(String text) {
        return text == null ? "" : text;
    }

    private String escapeJson(String text) {
        return nvl(text)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
