package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import com.google.protobuf.Descriptors;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 手写协议映射类与 proto 共享同一份字段清单的契约测试。
 *
 * 网关的 27 个 Http* DTO（PythonSandboxGatewayServiceImpl 的内部类）是 proto 消息与
 * Python 沙箱 snake_case JSON 之间的手写镜像：请求方向由手写 setXxx 从 proto 搬进 DTO
 * 再由 Jackson 序列化，响应方向由 Jackson 反序列化进 DTO 再逐字段搬回 proto。这份
 * 手写清单没有编译期保证——proto 或 Python 模型加/删一个字段时，DTO 可能被漏改，
 * 线上形态就会悄悄漂移。本测试用 protobuf 描述符（Descriptors.Descriptor）遍历每个
 * proto 消息的字段名（lowerCamel 转 snake_case），与 Jackson 内省出的 DTO 属性集合
 * 做相等断言，把漂移变成测试失败。
 *
 * 已知差异在 KNOWN_PROTO_ONLY / KNOWN_DTO_ONLY 登记表里显式登记（新增 DTO 时必须
 * 同步登记，否则断言失败）：
 *  - proto 独有：error / error_detail 由网关在分类失败时合成，不下发也不从沙箱读取
 *    （ExecuteResponse、TaskStatusResponse 的 error 例外——HttpTask 读任务体里的
 *    error 文本，只有 error_detail 是合成的）；TaskResultResponse 的 task_id/status/
 *    error 三字段由网关从 GET /tasks/{id} 任务体合成，不再来自 /result 端点。
 *  - DTO 独有：HttpTask.result（单次往返加入，对应完整 Task 的 result 键，proto
 *    TaskStatusResponse 没有对应字段）；HttpExecuteResult.artifacts（Python ExecuteResult
 *    的自由映射字段，网关只从中提取 timings，proto 无对应）。
 *
 * 说明：方案原文「手写映射类改为由 protobuf 定义生成 / JsonFormat」这条路线经评估
 * 不采用，理由（写在这里供后人复核）：
 *  1. JsonFormat.printer() 输出 lowerCamel（preservingProtoFieldNames() 也只是 proto
 *     原名，本 proto 原名同样是 lowerCamel），而沙箱 pydantic 模型要求 snake_case 键，
 *     必须再配一层键名转换，「删掉 27 个类」的收益不存在；
 *  2. JsonFormat 默认把 int64 打成 JSON 字符串，而现在的线上形态是 JSON 数字
 *     （memory_limit_bytes 等，被 strict 请求体断言锁定）；
 *  3. JsonFormat 默认省略等于默认值的字段：code=""、dataset_ids=[]、两个 CSV 空串
 *     等恒在键会消失，Python 端 code 是必填字段会 422，三个 strict 线上形态测试
 *     （ImplTest/D14Test 的 strict=true 断言）全部会变。
 */
class PythonSandboxGatewayProtoMappingContractTest {

    /** DTO 内省用的 Jackson 映射器：与 RestTemplate 默认转换器同一套可见属性规则。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 登记表：proto 侧独有字段（消息名 → snake_case 字段集）。这些字段不出现在
     * DTO 上是契约内行为。error/error_detail 由网关合成；TaskResultResponse 的
     * task_id/status/error 由网关从任务体合成。
     */
    private static final Set<String> ERROR_FIELDS = Set.of("error", "error_detail");
    private static final java.util.Map<String, Set<String>> KNOWN_PROTO_ONLY = java.util.Map.ofEntries(
            java.util.Map.entry("ExecuteResponse", ERROR_FIELDS),
            java.util.Map.entry("AcquireWorkspaceResponse", ERROR_FIELDS),
            java.util.Map.entry("DeleteWorkspaceResponse", ERROR_FIELDS),
            java.util.Map.entry("SealWorkspaceResponse", ERROR_FIELDS),
            java.util.Map.entry("QueryWorkspaceResponse", ERROR_FIELDS),
            java.util.Map.entry("ListWorkspaceExpiryCandidatesResponse", ERROR_FIELDS),
            java.util.Map.entry("GetTaskByOperationIdResponse", Set.of("error_detail")),
            java.util.Map.entry("CancelTaskResponse", Set.of("error_detail")),
            java.util.Map.entry("TaskStatusResponse", Set.of("error_detail")),
            java.util.Map.entry("TaskResultResponse", Set.of("task_id", "status", "error", "error_detail")));

    /**
     * 登记表：DTO 侧独有字段（消息名 → snake_case 字段集）。result 是单次往返
     * 加入的完整 Task 内嵌结果；artifacts 是 Python ExecuteResult 的自由映射字段，
     * 网关只从中提取 timings，proto 无对应。
     */
    private static final java.util.Map<String, Set<String>> KNOWN_DTO_ONLY = java.util.Map.of(
            "TaskStatusResponse", Set.of("result"),
            "TaskResultResponse", Set.of("artifacts"));

    /** 27 对（proto 消息 ↔ DTO）的完整清单；每个 DTO 恰好出现一次。 */
    private static Stream<org.junit.jupiter.params.provider.Arguments> mappingPairs() {
        Class<?> dto = PythonSandboxGatewayServiceImpl.class;
        return Stream.of(
                pair("ExecuteRequest", world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest.getDescriptor(), dto.getDeclaredClasses(), "HttpExecuteRequest"),
                pair("ExecuteResponse", world.willfrog.alphafrogmicro.sandbox.idl.ExecuteResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpCreateTaskResponse"),
                pair("AcquireWorkspaceRequest", world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceRequest.getDescriptor(), dto.getDeclaredClasses(), "HttpAcquireWorkspaceRequest"),
                pair("WorkspaceInfo", world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceInfo.getDescriptor(), dto.getDeclaredClasses(), "HttpWorkspaceInfo"),
                pair("AcquireWorkspaceResponse", world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpAcquireWorkspaceResponse"),
                pair("DeleteWorkspaceRequest", world.willfrog.alphafrogmicro.sandbox.idl.DeleteWorkspaceRequest.getDescriptor(), dto.getDeclaredClasses(), "HttpDeleteWorkspaceRequest"),
                pair("DeleteWorkspaceResponse", world.willfrog.alphafrogmicro.sandbox.idl.DeleteWorkspaceResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpDeleteWorkspaceResponse"),
                pair("SealWorkspaceRequest", world.willfrog.alphafrogmicro.sandbox.idl.SealWorkspaceRequest.getDescriptor(), dto.getDeclaredClasses(), "HttpSealWorkspaceRequest"),
                pair("SealWorkspaceResponse", world.willfrog.alphafrogmicro.sandbox.idl.SealWorkspaceResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpSealWorkspaceResponse"),
                pair("QueryWorkspaceRequest", world.willfrog.alphafrogmicro.sandbox.idl.QueryWorkspaceRequest.getDescriptor(), dto.getDeclaredClasses(), "HttpQueryWorkspaceRequest"),
                pair("QueryWorkspaceResponse", world.willfrog.alphafrogmicro.sandbox.idl.QueryWorkspaceResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpQueryWorkspaceResponse"),
                pair("ListWorkspaceExpiryCandidatesRequest", world.willfrog.alphafrogmicro.sandbox.idl.ListWorkspaceExpiryCandidatesRequest.getDescriptor(), dto.getDeclaredClasses(), "HttpExpiryCandidatesRequest"),
                pair("WorkspaceExpiryCandidate", world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceExpiryCandidate.getDescriptor(), dto.getDeclaredClasses(), "HttpExpiryCandidate"),
                pair("ListWorkspaceExpiryCandidatesResponse", world.willfrog.alphafrogmicro.sandbox.idl.ListWorkspaceExpiryCandidatesResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpExpiryCandidatesResponse"),
                pair("GetTaskByOperationIdResponse", world.willfrog.alphafrogmicro.sandbox.idl.GetTaskByOperationIdResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpOperationLookupResponse"),
                pair("CancelTaskRequest", world.willfrog.alphafrogmicro.sandbox.idl.CancelTaskRequest.getDescriptor(), dto.getDeclaredClasses(), "HttpCancelTaskRequest"),
                pair("TaskIdCancelTarget", world.willfrog.alphafrogmicro.sandbox.idl.TaskIdCancelTarget.getDescriptor(), dto.getDeclaredClasses(), "HttpTaskIdCancelTarget"),
                pair("OperationCancelTarget", world.willfrog.alphafrogmicro.sandbox.idl.OperationCancelTarget.getDescriptor(), dto.getDeclaredClasses(), "HttpOperationCancelTarget"),
                pair("CancelTaskResponse", world.willfrog.alphafrogmicro.sandbox.idl.CancelTaskResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpCancelTaskResponse"),
                pair("TaskStatusResponse", world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpTask"),
                pair("TaskResultResponse", world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse.getDescriptor(), dto.getDeclaredClasses(), "HttpExecuteResult"),
                pair("CollectedArtifactFile", world.willfrog.alphafrogmicro.sandbox.idl.CollectedArtifactFile.getDescriptor(), dto.getDeclaredClasses(), "HttpCollectedArtifact"),
                pair("SkippedArtifactFile", world.willfrog.alphafrogmicro.sandbox.idl.SkippedArtifactFile.getDescriptor(), dto.getDeclaredClasses(), "HttpSkippedArtifact"),
                pair("SandboxResourceUsage", world.willfrog.alphafrogmicro.sandbox.idl.SandboxResourceUsage.getDescriptor(), dto.getDeclaredClasses(), "HttpSandboxResourceUsage"),
                pair("FinanceRecordChannelMetadata", world.willfrog.alphafrogmicro.sandbox.idl.FinanceRecordChannelMetadata.getDescriptor(), dto.getDeclaredClasses(), "HttpFinanceRecordChannel"),
                pair("SandboxEnvironmentIdentity", world.willfrog.alphafrogmicro.sandbox.idl.SandboxEnvironmentIdentity.getDescriptor(), dto.getDeclaredClasses(), "HttpExecutionEnvironment"),
                pair("SandboxPackageApi", world.willfrog.alphafrogmicro.sandbox.idl.SandboxPackageApi.getDescriptor(), dto.getDeclaredClasses(), "HttpSandboxPackageApi"));
    }

    private static org.junit.jupiter.params.provider.Arguments pair(
            String protoMessageName, Descriptors.Descriptor descriptor, Class<?>[] dtoClasses, String dtoSimpleName) {
        Class<?> dtoClass = null;
        for (Class<?> candidate : dtoClasses) {
            if (candidate.getSimpleName().equals(dtoSimpleName)) {
                dtoClass = candidate;
                break;
            }
        }
        if (dtoClass == null) {
            throw new IllegalStateException("DTO class not found on gateway impl: " + dtoSimpleName);
        }
        return org.junit.jupiter.params.provider.Arguments.of(protoMessageName, descriptor, dtoClass);
    }

    @ParameterizedTest(name = "[{index}] {0} <-> {2}")
    @MethodSource("mappingPairs")
    void dtoFieldSetMatchesProtoFieldSet(
            String protoMessageName, Descriptors.Descriptor descriptor, Class<?> dtoClass) {
        Set<String> protoNames = new TreeSet<>();
        for (Descriptors.FieldDescriptor field : descriptor.getFields()) {
            protoNames.add(toSnakeCase(field.getName()));
        }
        Set<String> dtoNames = new TreeSet<>(jacksonPropertyNames(dtoClass));

        // 登记表里登记过的差异从两边各自剔除；剩余集合必须相等。
        Set<String> protoOnly = new TreeSet<>(
                KNOWN_PROTO_ONLY.getOrDefault(protoMessageName, Set.of()));
        Set<String> dtoOnly = new TreeSet<>(
                KNOWN_DTO_ONLY.getOrDefault(protoMessageName, Set.of()));
        Set<String> expectedProtoSide = new TreeSet<>(protoNames);
        expectedProtoSide.removeAll(protoOnly);
        Set<String> expectedDtoSide = new TreeSet<>(dtoNames);
        expectedDtoSide.removeAll(dtoOnly);

        assertEquals(expectedProtoSide, expectedDtoSide,
                () -> protoMessageName + " <-> " + dtoClass.getSimpleName()
                        + " 字段清单漂移：proto 侧(" + protoNames + ") 减登记差异(" + protoOnly
                        + ") 应等于 DTO 侧(" + dtoNames + ") 减登记差异(" + dtoOnly + ")。"
                        + "若字段确属契约内差异，请同步更新 KNOWN_PROTO_ONLY / KNOWN_DTO_ONLY 登记表；"
                        + "若是漏改的手写映射，请补齐 DTO 字段。");
    }

    /** 登记表本身必须完整：27 对里登记的差异字段必须真实存在于对应一侧。 */
    @ParameterizedTest(name = "[{index}] {0} registry entries must reference real fields")
    @MethodSource("mappingPairs")
    void registryEntriesReferenceRealFields(
            String protoMessageName, Descriptors.Descriptor descriptor, Class<?> dtoClass) {
        Set<String> protoNames = new TreeSet<>();
        for (Descriptors.FieldDescriptor field : descriptor.getFields()) {
            protoNames.add(toSnakeCase(field.getName()));
        }
        Set<String> dtoNames = new TreeSet<>(jacksonPropertyNames(dtoClass));
        for (String name : KNOWN_PROTO_ONLY.getOrDefault(protoMessageName, Set.of())) {
            assertTrue(protoNames.contains(name),
                    protoMessageName + " 登记的 proto 独有字段 " + name + " 在 proto 上不存在");
            assertTrue(!dtoNames.contains(name),
                    protoMessageName + " 登记的 proto 独有字段 " + name + " 如今 DTO 上也有——"
                            + "差异已消失，请从 KNOWN_PROTO_ONLY 删除");
        }
        for (String name : KNOWN_DTO_ONLY.getOrDefault(protoMessageName, Set.of())) {
            assertTrue(dtoNames.contains(name),
                    protoMessageName + " 登记的 DTO 独有字段 " + name + " 在 DTO 上不存在");
            assertTrue(!protoNames.contains(name),
                    protoMessageName + " 登记的 DTO 独有字段 " + name + " 如今 proto 上也有——"
                            + "差异已消失，请从 KNOWN_DTO_ONLY 删除");
        }
    }

    /**
     * Jackson 内省 DTO 的可见属性名。@JsonInclude 只影响序列化输出、
     * @JsonIgnore 才会剔除属性——当前 27 个 DTO 没有任何 @JsonIgnore；
     * 若将来加了，被剔除的字段必须登记进 KNOWN_*_ONLY，否则等值断言会失败。
     */
    private static Set<String> jacksonPropertyNames(Class<?> dtoClass) {
        JavaType type = MAPPER.constructType(dtoClass);
        BeanDescription description = MAPPER.getSerializationConfig().introspect(type);
        Set<String> names = new TreeSet<>();
        for (BeanPropertyDefinition property : description.findProperties()) {
            names.add(property.getName());
        }
        return names;
    }

    /** proto lowerCamel（或 proto3 显式 snake，如 downstream_http_status）→ snake_case。 */
    private static String toSnakeCase(String protoFieldName) {
        return protoFieldName.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }
}
