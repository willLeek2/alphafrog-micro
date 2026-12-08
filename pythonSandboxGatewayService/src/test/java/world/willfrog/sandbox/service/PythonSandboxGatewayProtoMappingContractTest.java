package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.CancelTaskRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.FinanceRecordChannelMetadata;
import world.willfrog.alphafrogmicro.sandbox.idl.OperationCancelTarget;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxResourceUsage;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskIdCancelTarget;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceInfo;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 共享编解码器与 proto 的契约测试。
 *
 * 网关与 Python 沙箱之间的请求/应答体全部由 SandboxProtoJsonCodec 按
 * pythonSandbox.proto 的运行时描述符编解码，字段清单的唯一真实来源是 proto。
 * 此前网关维护 27 个手写 Http* 镜像类与逐字段搬运函数，proto 加删字段时镜像
 * 可能被漏改，线上形态会悄悄漂移——现在镜像类已整体删除，本测试从三个方向
 * 锁定契约：
 * <ol>
 *   <li>结构性：网关实现类上不再存在任何 Http* 手写镜像内部类。</li>
 *   <li>编解码契约：遍历 proto 文件里的全部消息描述符（含嵌套子消息），逐消息
 *       验证 snake_case 键名、int64 序列化为 JSON 数字而非字符串、optional/
 *       oneof 存在性、repeated 列表、bytes Base64 往返、枚举名字映射、oneof
 *       互斥、缺省实例整键省略（绝不输出 null）、全字段往返一致。</li>
 *   <li>防伪造：跳过清单登记的字段（网关合成的 error_detail、取结果路径由外层
 *       任务体填写的 task_id/status/error）不会被下游 JSON 写入；未知 JSON 键
 *       安全忽略；repeated 消息里单条坏元素（非法 base64）只跳过该条。</li>
 * </ol>
 */
class PythonSandboxGatewayProtoMappingContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 27 对（proto 消息 ↔ 已删除的手写镜像类）对应的 proto 消息名，外加此前
     * 无镜像的三个查询请求消息与 SandboxErrorDetail（错误明细只由网关合成），
     * 共 31 个顶层消息，全部纳入编解码契约覆盖。
     */
    private static final Set<String> COVERED_MESSAGE_NAMES = Set.of(
            "ExecuteRequest", "ExecuteResponse",
            "GetTaskStatusRequest", "TaskStatusResponse",
            "GetTaskResultRequest", "TaskResultResponse",
            "CollectedArtifactFile", "SkippedArtifactFile",
            "SandboxResourceUsage", "FinanceRecordChannelMetadata",
            "SandboxPackageApi", "SandboxEnvironmentIdentity",
            "GetTaskByOperationIdRequest", "SandboxErrorDetail", "GetTaskByOperationIdResponse",
            "TaskIdCancelTarget", "OperationCancelTarget", "CancelTaskRequest", "CancelTaskResponse",
            "WorkspaceInfo", "AcquireWorkspaceRequest", "AcquireWorkspaceResponse",
            "DeleteWorkspaceRequest", "DeleteWorkspaceResponse",
            "SealWorkspaceRequest", "SealWorkspaceResponse",
            "QueryWorkspaceRequest", "QueryWorkspaceResponse",
            "ListWorkspaceExpiryCandidatesRequest", "WorkspaceExpiryCandidate",
            "ListWorkspaceExpiryCandidatesResponse");

    /** proto 文件里的全部消息描述符（顶层 + 嵌套子消息）。 */
    private static Stream<Descriptors.Descriptor> allProtoMessages() {
        List<Descriptors.Descriptor> descriptors = new ArrayList<>();
        for (Descriptors.Descriptor topLevel
                : world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest.getDescriptor()
                .getFile().getMessageTypes()) {
            collectDescriptors(topLevel, descriptors);
        }
        return descriptors.stream();
    }

    private static void collectDescriptors(Descriptors.Descriptor descriptor,
                                           List<Descriptors.Descriptor> out) {
        out.add(descriptor);
        for (Descriptors.Descriptor nested : descriptor.getNestedTypes()) {
            collectDescriptors(nested, out);
        }
    }

    // ------------------------------------------------------------------
    // 结构性：手写镜像内部类清零
    // ------------------------------------------------------------------

    @Test
    void gatewayHasNoHandwrittenHttpMirrorInnerClasses() {
        for (Class<?> candidate : PythonSandboxGatewayServiceImpl.class.getDeclaredClasses()) {
            assertFalse(candidate.getSimpleName().startsWith("Http"),
                    "网关实现类上不得再保留任何手写 Http* 协议镜像内部类，发现: "
                            + candidate.getSimpleName());
        }
    }

    @Test
    void codecContractCoversEveryFormerMirrorMessage() {
        Set<String> actualNames = new HashSet<>();
        allProtoMessages().forEach(descriptor -> actualNames.add(descriptor.getName()));
        for (String name : COVERED_MESSAGE_NAMES) {
            assertTrue(actualNames.contains(name),
                    "proto 文件缺少编解码契约覆盖的消息: " + name);
        }
    }

    // ------------------------------------------------------------------
    // 键名规则
    // ------------------------------------------------------------------

    @Test
    void protoFieldNamesConvertToSandboxSnakeCase() {
        assertEquals("memory_limit_bytes", SandboxProtoJsonCodec.toSnakeCase("memoryLimitBytes"));
        assertEquals("collect_artifact_max_bytes",
                SandboxProtoJsonCodec.toSnakeCase("collectArtifactMaxBytes"));
        assertEquals("by_task_id", SandboxProtoJsonCodec.toSnakeCase("by_task_id"));
        assertEquals("downstream_http_status",
                SandboxProtoJsonCodec.toSnakeCase("downstream_http_status"));
        assertEquals("api_version", SandboxProtoJsonCodec.toSnakeCase("apiVersion"));
        assertEquals("sha256", SandboxProtoJsonCodec.toSnakeCase("sha256"));
        assertEquals("finance_record_channel",
                SandboxProtoJsonCodec.toSnakeCase("financeRecordChannel"));
    }

    // ------------------------------------------------------------------
    // 缺省形态：未设置键整键省略，绝不输出 null
    // ------------------------------------------------------------------

    @ParameterizedTest(name = "[{index}] {0} 缺省实例必须序列化为空对象")
    @MethodSource("allProtoMessages")
    void defaultInstanceSerializesToEmptyObjectWithoutNulls(Descriptors.Descriptor descriptor) {
        ObjectNode json = SandboxProtoJsonCodec.toJson(
                DynamicMessage.getDefaultInstance(descriptor), MAPPER);
        assertEquals(0, json.size(),
                descriptor.getName() + " 的缺省实例必须整键省略（沙箱侧模型是严格类型，"
                        + "null 值上线会被拒绝）: " + json);
        assertFalse(json.toString().contains("null"),
                descriptor.getName() + " 缺省实例不得序列化出任何 null 值: " + json);
    }

    // ------------------------------------------------------------------
    // 全字段往返（每个消息描述符一条用例）
    // ------------------------------------------------------------------

    @ParameterizedTest(name = "[{index}] {0} 全字段往返")
    @MethodSource("allProtoMessages")
    void codecRoundTripsEveryFieldWithSnakeCaseKeys(Descriptors.Descriptor descriptor) {
        DynamicMessage sample = sampleMessage(descriptor);
        ObjectNode json = SandboxProtoJsonCodec.toJson(sample, MAPPER);

        for (Descriptors.FieldDescriptor fd : descriptor.getFields()) {
            String key = SandboxProtoJsonCodec.toSnakeCase(fd.getName());
            boolean populated = isPopulated(sample, fd);
            // 已设置字段必须以 snake_case 键出现；未设置字段（oneof 第二成员）
            // 必须整键缺席。
            assertEquals(populated, json.has(key),
                    descriptor.getName() + "." + fd.getName()
                            + (populated ? " 已设置，JSON 必须带键 " + key
                            : " 未设置，JSON 必须整键省略 " + key));
            if (!populated) {
                continue;
            }
            JsonNode valueNode = json.get(key);
            if (fd.isRepeated()) {
                assertTrue(valueNode.isArray(),
                        descriptor.getName() + "." + fd.getName() + " 必须序列化为 JSON 数组");
                assertEquals(sample.getRepeatedFieldCount(fd), valueNode.size(),
                        descriptor.getName() + "." + fd.getName() + " 数组长度必须与消息一致");
            }
            // int64 一律 JSON 数字，绝不打引号（JsonFormat 的字符串形态不可接受）。
            if (fd.getJavaType() == Descriptors.FieldDescriptor.JavaType.LONG) {
                JsonNode numberNode = fd.isRepeated() ? valueNode.get(0) : valueNode;
                assertTrue(numberNode.isNumber(),
                        descriptor.getName() + "." + fd.getName()
                                + " (int64) 必须序列化为 JSON 数字，实际: " + numberNode);
            }
            // 枚举一律序列化为枚举名。
            if (fd.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM) {
                JsonNode nameNode = fd.isRepeated() ? valueNode.get(0) : valueNode;
                assertTrue(nameNode.isTextual(),
                        descriptor.getName() + "." + fd.getName() + " (enum) 必须序列化为名字字符串");
                String expectedName = fd.isRepeated()
                        ? ((Descriptors.EnumValueDescriptor) sample.getRepeatedField(fd, 0)).getName()
                        : ((Descriptors.EnumValueDescriptor) sample.getField(fd)).getName();
                assertEquals(expectedName, nameNode.asText());
            }
            // bytes 走标准 Base64，且必须能无损解回原字节。
            if (fd.getJavaType() == Descriptors.FieldDescriptor.JavaType.BYTE_STRING) {
                JsonNode base64Node = fd.isRepeated() ? valueNode.get(0) : valueNode;
                assertTrue(base64Node.isTextual(),
                        descriptor.getName() + "." + fd.getName() + " (bytes) 必须序列化为 Base64 字符串");
                ByteString expected = (ByteString) (fd.isRepeated()
                        ? sample.getRepeatedField(fd, 0) : sample.getField(fd));
                byte[] decoded = Base64.getDecoder().decode(base64Node.asText());
                assertEquals(ByteString.copyFrom(decoded), expected,
                        descriptor.getName() + "." + fd.getName() + " Base64 必须无损往返");
            }
        }

        Message rebuilt = SandboxProtoJsonCodec.mergeFromJson(
                json, DynamicMessage.newBuilder(descriptor)).build();
        assertEquals(sample, rebuilt, descriptor.getName() + " 全字段序列化/反序列化往返必须一致");
    }

    /** 样例字段是否会被序列化：repeated 看长度，其余按存在性/非缺省值判断。 */
    private static boolean isPopulated(DynamicMessage sample, Descriptors.FieldDescriptor fd) {
        if (fd.isRepeated()) {
            return sample.getRepeatedFieldCount(fd) > 0;
        }
        if (fd.hasPresence()) {
            return sample.hasField(fd);
        }
        return !sample.getField(fd).equals(fd.getDefaultValue());
    }

    // ------------------------------------------------------------------
    // 空嵌套对象保留父消息存在性
    // ------------------------------------------------------------------

    @Test
    void emptyNestedMessageObjectPreservesParentPresence() throws Exception {
        // 工作区信息子消息存在但没有任何字段：JSON 里必须是 {}，往返后父消息的
        // hasWorkspace() 必须仍为 true（可携带空子消息是合法业务形态）。
        AcquireWorkspaceResponse withEmptyWorkspace = AcquireWorkspaceResponse.newBuilder()
                .setWorkspace(WorkspaceInfo.getDefaultInstance())
                .build();
        ObjectNode json = SandboxProtoJsonCodec.toJson(withEmptyWorkspace, MAPPER);
        assertTrue(json.has("workspace"), "已设置的嵌套消息必须写键: " + json);
        assertTrue(json.get("workspace").isObject(), "嵌套消息必须写成对象: " + json);
        assertEquals(0, json.get("workspace").size(), "空嵌套消息必须写成 {}: " + json);
        AcquireWorkspaceResponse rebuilt = AcquireWorkspaceResponse.parseFrom(
                SandboxProtoJsonCodec.mergeFromJson(
                        json, DynamicMessage.newBuilder(AcquireWorkspaceResponse.getDescriptor()))
                        .build().toByteArray());
        assertTrue(rebuilt.hasWorkspace(), "空嵌套对象 {} 往返后父消息 presence 必须保留");

        // v5 通道空批次：父消息存在 + 全部字段缺省，同样靠 {} 保住 has*() 语义。
        TaskResultResponse emptyBatch = TaskResultResponse.newBuilder()
                .setResourceUsage(SandboxResourceUsage.getDefaultInstance())
                .setFinanceRecordChannel(FinanceRecordChannelMetadata.getDefaultInstance())
                .build();
        ObjectNode resultJson = SandboxProtoJsonCodec.toJson(emptyBatch, MAPPER);
        assertTrue(resultJson.get("resource_usage").isObject());
        assertTrue(resultJson.get("finance_record_channel").isObject());
        TaskResultResponse resultRebuilt = TaskResultResponse.parseFrom(
                SandboxProtoJsonCodec.mergeFromJson(
                        resultJson, DynamicMessage.newBuilder(TaskResultResponse.getDescriptor()))
                        .build().toByteArray());
        assertTrue(resultRebuilt.hasResourceUsage(), "空用量子消息往返后 presence 必须保留");
        assertTrue(resultRebuilt.hasFinanceRecordChannel(), "空通道子消息往返后 presence 必须保留");
    }

    // ------------------------------------------------------------------
    // oneof 互斥
    // ------------------------------------------------------------------

    @Test
    void oneofCancelTargetsStayMutuallyExclusiveAcrossRoundTrip() throws Exception {
        CancelTaskRequest byTask = CancelTaskRequest.newBuilder()
                .setCancelRequestId("cancel-1")
                .setByTaskId(TaskIdCancelTarget.newBuilder().setTaskId("task-1"))
                .setReason("USER_REQUEST")
                .build();
        ObjectNode json = SandboxProtoJsonCodec.toJson(byTask, MAPPER);
        assertTrue(json.has("by_task_id"), "已选的 oneof 成员必须写键: " + json);
        assertFalse(json.has("by_operation"), "未选的 oneof 成员必须整键缺席: " + json);
        CancelTaskRequest rebuilt = CancelTaskRequest.parseFrom(
                SandboxProtoJsonCodec.mergeFromJson(
                        json, DynamicMessage.newBuilder(CancelTaskRequest.getDescriptor()))
                        .build().toByteArray());
        assertEquals(CancelTaskRequest.TargetCase.BY_TASK_ID, rebuilt.getTargetCase());
        assertEquals("task-1", rebuilt.getByTaskId().getTaskId());

        // 反方向同理：按操作号目标出现时按任务号目标不得出现。
        CancelTaskRequest byOperation = CancelTaskRequest.newBuilder()
                .setCancelRequestId("cancel-2")
                .setByOperation(OperationCancelTarget.newBuilder()
                        .setOperationId("run:call:1")
                        .setRequestFingerprint("sha256:" + "a".repeat(64)))
                .build();
        ObjectNode operationJson = SandboxProtoJsonCodec.toJson(byOperation, MAPPER);
        assertTrue(operationJson.has("by_operation"));
        assertFalse(operationJson.has("by_task_id"));
        CancelTaskRequest operationRebuilt = CancelTaskRequest.parseFrom(
                SandboxProtoJsonCodec.mergeFromJson(
                        operationJson, DynamicMessage.newBuilder(CancelTaskRequest.getDescriptor()))
                        .build().toByteArray());
        assertEquals(CancelTaskRequest.TargetCase.BY_OPERATION, operationRebuilt.getTargetCase());
        assertEquals("run:call:1", operationRebuilt.getByOperation().getOperationId());
    }

    // ------------------------------------------------------------------
    // 未知键安全忽略 / 非对象节点安全
    // ------------------------------------------------------------------

    @Test
    void unknownJsonKeysAreIgnoredSafely() throws Exception {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("task_id", "task-1");
        json.put("status", "RUNNING");
        // TaskStatusResponse 上不存在的键：完整 Task 的 result、自由映射 artifacts、
        // 以及任何未登记的新键都必须被安全忽略，而不是报错或写入。
        json.putObject("result").put("exit_code", 0);
        json.putObject("artifacts").put("timings", 12);
        json.put("completely_unknown", 123);

        TaskStatusResponse rebuilt = TaskStatusResponse.parseFrom(
                SandboxProtoJsonCodec.mergeFromJson(
                        json, DynamicMessage.newBuilder(TaskStatusResponse.getDescriptor()))
                        .build().toByteArray());
        assertEquals("task-1", rebuilt.getTaskId());
        assertEquals("RUNNING", rebuilt.getStatus());
    }

    @Test
    void mergeFromJsonToleratesMissingOrNonObjectNodes() throws Exception {
        TaskStatusResponse.Builder builder = TaskStatusResponse.newBuilder().setTaskId("keep");
        assertSame(builder, SandboxProtoJsonCodec.mergeFromJson(null, builder));
        assertSame(builder, SandboxProtoJsonCodec.mergeFromJson(MAPPER.readTree("null"), builder));
        assertSame(builder, SandboxProtoJsonCodec.mergeFromJson(MAPPER.readTree("\"text\""), builder));
        assertSame(builder, SandboxProtoJsonCodec.mergeFromJson(MAPPER.readTree("[]"), builder));
        assertEquals("keep", builder.getTaskId());
        assertEquals("", builder.getStatus());
    }

    // ------------------------------------------------------------------
    // repeated 消息元素的单条容错
    // ------------------------------------------------------------------

    @Test
    void invalidBase64ElementIsSkippedWithoutLosingTheWholeResult() throws Exception {
        ObjectNode json = MAPPER.createObjectNode();
        ArrayNode collected = json.putArray("collected_artifacts");
        ObjectNode good = collected.addObject();
        good.put("filename", "a.csv");
        good.put("gzip_data", Base64.getEncoder().encodeToString(
                "good-bytes".getBytes(StandardCharsets.UTF_8)));
        good.put("size_bytes", 10);
        ObjectNode broken = collected.addObject();
        broken.put("filename", "broken.bin");
        broken.put("gzip_data", "not-valid-base64!!!");
        ObjectNode plain = collected.addObject();
        plain.put("filename", "c.csv");

        TaskResultResponse rebuilt = TaskResultResponse.parseFrom(
                SandboxProtoJsonCodec.mergeFromJson(
                        json, DynamicMessage.newBuilder(TaskResultResponse.getDescriptor()))
                        .build().toByteArray());
        assertEquals(2, rebuilt.getCollectedArtifactsCount(),
                "单条坏 base64 元素必须被跳过，其余元素照常解码");
        assertEquals("a.csv", rebuilt.getCollectedArtifacts(0).getFilename());
        assertEquals("good-bytes", rebuilt.getCollectedArtifacts(0).getGzipData().toStringUtf8());
        assertEquals("c.csv", rebuilt.getCollectedArtifacts(1).getFilename());
    }

    // ------------------------------------------------------------------
    // 跳过清单：网关合成字段不可被下游 JSON 伪造
    // ------------------------------------------------------------------

    @Test
    void skipListPreventsDownstreamFromForgingGatewaySynthesizedFields() throws Exception {
        ObjectNode resultJson = MAPPER.createObjectNode();
        resultJson.put("task_id", "forged-task");
        resultJson.put("status", "SUCCEEDED");
        resultJson.put("error", "forged-error");
        resultJson.putObject("error_detail")
                .put("category", "SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT")
                .put("downstream_http_status", 409);
        resultJson.put("exit_code", -1);
        resultJson.put("stderr", "real stderr");

        TaskResultResponse.Builder builder = TaskResultResponse.newBuilder()
                .setTaskId("outer-task")
                .setStatus("FAILED");
        SandboxProtoJsonCodec.mergeFromJson(resultJson, builder,
                Set.of("taskId", "status", "error", "errorDetail"));
        assertEquals("outer-task", builder.getTaskId(), "task_id 必须由外层任务体提供，不可伪造");
        assertEquals("FAILED", builder.getStatus(), "status 必须由外层任务体提供，不可伪造");
        assertEquals("", builder.getError(), "error 必须由外层任务体提供，不可伪造");
        assertFalse(builder.hasErrorDetail(), "error_detail 由网关合成，绝不可被下游 JSON 写入");
        assertEquals(-1, builder.getExitCode());
        assertEquals("real stderr", builder.getStderr());

        // 状态查询路径同样不可伪造 error_detail。
        ObjectNode statusJson = MAPPER.createObjectNode();
        statusJson.put("status", "RUNNING");
        statusJson.putObject("error_detail")
                .put("category", "SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE");
        TaskStatusResponse.Builder statusBuilder = TaskStatusResponse.newBuilder();
        SandboxProtoJsonCodec.mergeFromJson(statusJson, statusBuilder, Set.of("errorDetail"));
        assertEquals("RUNNING", statusBuilder.getStatus());
        assertFalse(statusBuilder.hasErrorDetail(), "error_detail 由网关合成，绝不可被下游 JSON 写入");
    }

    // ------------------------------------------------------------------
    // 非法或越界数值必须抛异常拒绝，绝不静默退回缺省值
    // ------------------------------------------------------------------

    @Test
    void malformedOrOutOfRangeNumericAndTypedFieldsAreRejected() throws Exception {
        // 非数字文本、超出 int32 范围的数字、小数写入 int32 字段一律抛异常。
        ObjectNode badIntText = MAPPER.createObjectNode().put("exit_code", "abc");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(badIntText, TaskResultResponse.newBuilder()));

        ObjectNode overflowInt = MAPPER.createObjectNode().put("exit_code", 9_999_999_999_999L);
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(overflowInt, TaskResultResponse.newBuilder()));

        ObjectNode fractionalInt = MAPPER.createObjectNode().put("exit_code", 1.5);
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(fractionalInt, TaskResultResponse.newBuilder()));

        // 非数字文本或超出 int64 范围的数值写入 int64 字段一律抛异常。
        ObjectNode badLongText = MAPPER.createObjectNode().put("memory_peak_bytes", "not-a-long");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(badLongText, SandboxResourceUsage.newBuilder()));

        JsonNode overflowLong = MAPPER.readTree("{\"memory_peak_bytes\":99999999999999999999999}");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(overflowLong, SandboxResourceUsage.newBuilder()));

        // 非法布尔、非对象嵌套消息、非数组 repeated 字段一律抛异常。
        ObjectNode badBool = MAPPER.createObjectNode().put("retryable", "maybe");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(badBool, TaskResultResponse.newBuilder()));

        ObjectNode badNested = MAPPER.createObjectNode().put("resource_usage", "not-an-object");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(badNested, TaskResultResponse.newBuilder()));

        ObjectNode badRepeated = MAPPER.createObjectNode().put("missing_fields", "not-an-array");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(badRepeated, SandboxResourceUsage.newBuilder()));

        // repeated 消息元素内的非法/越界数值与非对象元素同样必须抛异常拒绝，
        // 绝不能被单条 Base64 容错吞掉。
        JsonNode badArtifactSize = MAPPER.readTree(
                "{\"collected_artifacts\":[{\"filename\":\"a.csv\",\"size_bytes\":\"abc\"}]}");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(badArtifactSize, TaskResultResponse.newBuilder()));

        JsonNode overflowArtifactSize = MAPPER.readTree(
                "{\"collected_artifacts\":[{\"filename\":\"a.csv\",\"size_bytes\":99999999999999999999999}]}");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(overflowArtifactSize, TaskResultResponse.newBuilder()));

        JsonNode nonObjectArtifact = MAPPER.readTree(
                "{\"collected_artifacts\":[\"not-an-object\"]}");
        assertThrows(IllegalArgumentException.class, () ->
                SandboxProtoJsonCodec.mergeFromJson(nonObjectArtifact, TaskResultResponse.newBuilder()));

        // 合理的数字文本与布尔文本转换仍然保持支持。
        ObjectNode validTexts = MAPPER.createObjectNode();
        validTexts.put("exit_code", "-7");
        validTexts.put("retryable", "true");
        validTexts.putObject("resource_usage").put("memory_peak_bytes", "5368709120");
        TaskResultResponse.Builder validBuilder = TaskResultResponse.newBuilder();
        SandboxProtoJsonCodec.mergeFromJson(validTexts, validBuilder);
        assertEquals(-7, validBuilder.getExitCode());
        assertTrue(validBuilder.hasRetryable());
        assertTrue(validBuilder.getRetryable());
        assertEquals(5_368_709_120L, validBuilder.getResourceUsage().getMemoryPeakBytes());
    }

    // ------------------------------------------------------------------
    // 样例消息构造
    // ------------------------------------------------------------------

    /** 防消息自嵌套的兜底深度；本 proto 无自嵌套消息，纯防御。 */
    private static final int MAX_SAMPLE_DEPTH = 6;

    /** 为描述符构造一个全字段填充（oneof 只选第一个成员）的样例消息。 */
    private static DynamicMessage sampleMessage(Descriptors.Descriptor descriptor) {
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor);
        populateSample(builder, descriptor, 0);
        return builder.build();
    }

    private static void populateSample(Message.Builder builder,
                                       Descriptors.Descriptor descriptor, int depth) {
        Set<Descriptors.OneofDescriptor> populatedOneofs = new HashSet<>();
        for (Descriptors.FieldDescriptor fd : descriptor.getFields()) {
            if (fd.getContainingOneof() != null
                    && !populatedOneofs.add(fd.getContainingOneof())) {
                // oneof 成员互斥：整份样例只填每个 oneof 的第一个成员。
                continue;
            }
            if (fd.isRepeated()) {
                builder.addRepeatedField(fd, sampleValue(fd, depth, 1));
                builder.addRepeatedField(fd, sampleValue(fd, depth, 2));
            } else {
                builder.setField(fd, sampleValue(fd, depth, 0));
            }
        }
    }

    private static Object sampleValue(Descriptors.FieldDescriptor fd, int depth, int salt) {
        if (fd.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            if (depth >= MAX_SAMPLE_DEPTH) {
                return DynamicMessage.getDefaultInstance(fd.getMessageType());
            }
            DynamicMessage.Builder child = DynamicMessage.newBuilder(fd.getMessageType());
            populateSample(child, fd.getMessageType(), depth + 1);
            return child.build();
        }
        return sampleScalarValue(fd, salt);
    }

    /** 每个 proto 标量类型给一个稳定的非缺省样例值（布尔恒 true，保证会写键）。 */
    private static Object sampleScalarValue(Descriptors.FieldDescriptor fd, int salt) {
        switch (fd.getType()) {
            case INT32:
            case SINT32:
            case SFIXED32:
            case UINT32:
            case FIXED32:
                return 100 + salt;
            case INT64:
            case SINT64:
            case SFIXED64:
            case UINT64:
            case FIXED64:
                return 1_000_000_000_000L + salt;
            case FLOAT:
                return 1.5f * salt;
            case DOUBLE:
                return 2.5d * salt;
            case BOOL:
                return true;
            case STRING:
                return "sample-" + fd.getName() + "-" + salt;
            case BYTES:
                return ByteString.copyFromUtf8("payload-" + salt);
            case ENUM: {
                List<Descriptors.EnumValueDescriptor> values = fd.getEnumType().getValues();
                return values.get(Math.min(1, values.size() - 1));
            }
            default:
                throw new IllegalStateException("未支持的 proto 字段类型: " + fd.getType());
        }
    }
}
