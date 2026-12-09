package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCallDetailRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCallDetailResponse;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class LangchainCallDetailFacadeService {

    private final LangchainRunReadService runReadService;
    private final AgentRunObservabilityService observabilityService;
    private final AgentRunStateStore stateStore;
    private final ObjectMapper objectMapper;

    public GetAgentCallDetailResponse getCallDetail(GetAgentCallDetailRequest request) {
        String runId = request.getRunId();
        String callId = request.getCallId();
        String type = request.getType() == null ? "" : request.getType().trim();
        if (runId == null || runId.isBlank() || callId == null || callId.isBlank()) {
            return failure(AgentFacadeFailures.INVALID_ARGUMENT, "参数不合法");
        }
        if (!type.isEmpty() && !"llm".equals(type) && !"tool".equals(type)) {
            return failure(AgentFacadeFailures.INVALID_ARGUMENT, "参数不合法");
        }
        AgentRun run;
        try {
            run = request.getIsAdmin()
                    ? runReadService.requireReadableRunForAdmin(runId)
                    : runReadService.requireReadableRun(runId, request.getUserId());
        } catch (RuntimeException error) {
            AgentFacadeFailures.Failure failure = AgentFacadeFailures.classifyOrRethrow(error);
            return failure(failure.code(), failure.message());
        }
        Optional<TraceHit> hit = findTrace(
                observabilityService.loadObservabilityJson(run.getId(), run.getSnapshotJson()),
                callId,
                type);
        if (hit.isEmpty()) {
            return GetAgentCallDetailResponse.newBuilder()
                    .setSuccess(true)
                    .setErrorCode(AgentFacadeFailures.OK)
                    .setMessage("")
                    .setType(type)
                    .build();
        }
        TraceHit found = hit.get();
        String detailJson = loadDetail(run.getId(), callId, found.type());
        String rawContent = "";
        String rawMeta = "";
        if (request.getIncludeRaw()) {
            if ("llm".equals(found.type())) {
                rawContent = stateStore.loadLlmCallRawContent(run.getId(), callId).orElse("");
                rawMeta = stateStore.loadLlmCallRawMeta(run.getId(), callId).orElse("");
            } else {
                rawContent = detailJson;
            }
        }
        return GetAgentCallDetailResponse.newBuilder()
                .setSuccess(true)
                .setErrorCode(AgentFacadeFailures.OK)
                .setMessage("")
                .setType(found.type())
                .setObservabilityTraceJson(found.traceJson())
                .setDetailJson(nvl(detailJson))
                .setRawContentJson(nvl(rawContent))
                .setRawMetaJson(nvl(rawMeta))
                .build();
    }

    private String loadDetail(String runId, String callId, String type) {
        Optional<String> json = "tool".equals(type)
                ? stateStore.loadToolCallDetail(runId, callId)
                : stateStore.loadLlmCallDetail(runId, callId);
        return json.orElse("");
    }

    @SuppressWarnings("unchecked")
    private Optional<TraceHit> findTrace(String observabilityJson, String callId, String requestedType) {
        if (observabilityJson == null || observabilityJson.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> root;
        try {
            root = objectMapper.readValue(observabilityJson, Map.class);
        } catch (Exception e) {
            return Optional.empty();
        }
        Object diagnosticsObj = root.get("diagnostics");
        Map<String, Object> diagnostics = diagnosticsObj instanceof Map<?, ?> map
                ? (Map<String, Object>) map
                : Map.of();
        if (requestedType.isEmpty() || "llm".equals(requestedType)) {
            Optional<TraceHit> llm = firstTrace(diagnostics.get("llmTraces"), callId, "llm");
            if (llm.isPresent()) {
                return llm;
            }
        }
        if (requestedType.isEmpty() || "tool".equals(requestedType)) {
            return firstTrace(diagnostics.get("toolTraces"), callId, "tool");
        }
        return Optional.empty();
    }

    private Optional<TraceHit> firstTrace(Object tracesObj, String callId, String type) {
        if (!(tracesObj instanceof List<?> traces)) {
            return Optional.empty();
        }
        for (Object item : traces) {
            if (item instanceof Map<?, ?> trace && callId.equals(String.valueOf(trace.get("traceId")))) {
                try {
                    return Optional.of(new TraceHit(type, objectMapper.writeValueAsString(trace)));
                } catch (Exception e) {
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    private static GetAgentCallDetailResponse failure(String code, String message) {
        return GetAgentCallDetailResponse.newBuilder()
                .setSuccess(false)
                .setErrorCode(code)
                .setMessage(message)
                .build();
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private record TraceHit(String type, String traceJson) {
    }
}
