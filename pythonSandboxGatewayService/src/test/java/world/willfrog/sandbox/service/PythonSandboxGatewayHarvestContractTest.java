package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Message;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 收割字段线上契约（泳道实测教训）：ExecuteRequest 的 collectArtifacts /
 * collectArtifactMaxBytes 在开关关闭（缺省 false、上限 0）时必须整个键不出现在
 * 序列化产物里——此前镜像对象不经过共享编解码器，null 被序列化成
 * "collect_artifacts": null 下发，Python 沙箱模型该字段是严格 bool，422 拒绝后
 * agent 无限重试卡死 run。开关开启（true + 上限值）时两键必须出现，且是 JSON
 * 布尔与 JSON 数字（不是字符串）。本测试直接驱动共享编解码器序列化 proto 请求
 * 消息，复现 RestTemplate 消息转换器实际下发的线上形态。
 */
class PythonSandboxGatewayHarvestContractTest {

    @Test
    void nullHarvestFieldsAreOmittedFromWireJson() {
        Message request = ExecuteRequest.newBuilder().build();
        String json = SandboxProtoJsonCodec.toJson(request, new ObjectMapper()).toString();
        assertFalse(json.contains("collect_artifacts"), "关闭时 collect_artifacts 键不得上线: " + json);
        assertFalse(json.contains("collect_artifact_max_bytes"),
                "关闭时 collect_artifact_max_bytes 键不得上线: " + json);
    }

    @Test
    void harvestFieldsPresentOnWireJsonWhenSet() {
        Message request = ExecuteRequest.newBuilder()
                .setCollectArtifacts(true)
                .setCollectArtifactMaxBytes(10485760L)
                .build();
        String json = SandboxProtoJsonCodec.toJson(request, new ObjectMapper(),
                Set.of("datasetIds", "code", "libraries", "pathsDatasetCsv", "pathManifestCsv")).toString();
        assertTrue(json.contains("\"collect_artifacts\":true"), "开启时键必须以 JSON 布尔出现: " + json);
        assertTrue(json.contains("\"collect_artifact_max_bytes\":10485760"),
                "上限值时键必须以 JSON 数字出现（不得打引号）: " + json);
    }
}
