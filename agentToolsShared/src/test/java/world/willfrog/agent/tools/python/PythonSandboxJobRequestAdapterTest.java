package world.willfrog.agent.tools.python;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisResourceClass;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Python 沙箱创建请求的派发精简与旧形态恢复契约（V1.5 需求 02 第七步）。
 *
 * <p>请求本体精简成 15 个字段之后，部署本版本之前落库的派发证明里还存着旧的 28 字段形态
 * JSON。这里钉住三件事：默认 JsonFormat 遇到旧键确实会抛异常（所以恢复解析必须容忍未知
 * 字段，这不是可有可无的宽容）；容忍之后身份核对、字段值与载荷预览都和新形态完全一致；
 * 新派发的请求 JSON 里不再出现任何旧键。</p>
 */
class PythonSandboxJobRequestAdapterTest {

    /** 成员行上的外部作业身份：操作号就是幂等键本身。 */
    private static final String OPERATION_ID = "run-1:call-1--wi-0000:1";

    /** 各规范摘要字段的占位值：sha256: 加 64 位小写十六进制，与真实形态同构。 */
    private static final String SHA256_PLACEHOLDER = "sha256:" + "a".repeat(64);

    private final PythonSandboxJobRequestAdapter adapter = new PythonSandboxJobRequestAdapter();

    /** 与工具冻结事实同一套输入算出的规范规格（Java 侧指纹的唯一算法定义）。 */
    private CanonicalSandboxCreateSpec spec() {
        return new CanonicalSandboxCreateSpec(
                CanonicalSandboxCreateSpec.CURRENT_SCHEMA_VERSION,
                OPERATION_ID,
                SHA256_PLACEHOLDER,
                SHA256_PLACEHOLDER,
                DataAnalysisResourceClass.STANDARD,
                1024L,
                30_000L,
                "python-sandbox-v1",
                SHA256_PLACEHOLDER,
                SHA256_PLACEHOLDER);
    }

    /** 走真实派发路径（enrichForDispatch）拼出的「新 15 字段形态」请求。 */
    private ExecuteRequest dispatchedRequest() {
        ExecuteRequest base = ExecuteRequest.newBuilder()
                .setCode("print('ok')")
                .addLibraries("pandas")
                .addDatasetIds("ds-1")
                .setTimeoutSeconds(30)
                .build();
        DataAnalysisEstimate estimate = new DataAnalysisEstimate(
                2L, 3L, 1, 1.0d, 0, List.of(), DataAnalysisResourceClass.STANDARD, 1);
        return adapter.enrichForDispatch(base, estimate, spec());
    }

    /**
     * 在正常生成的新形态 JSON 上补齐 13 个已删除的旧键，还原部署前落库的旧 28 字段形态。
     * 旧键的键名与值都按协议删除前的真实取值形态来写。
     */
    private String oldFormStoredJson() {
        String newFormJson = adapter.durableCreateRequestJson(dispatchedRequest());
        String removedKeys = "\"capacityUnits\":1,\"estimatedRows\":2,\"estimatedBytes\":3,"
                + "\"fileCount\":1,\"timeoutMillis\":30000,"
                + "\"runtimeEnvironmentVersion\":\"python-sandbox-v1\","
                + "\"canonicalSpecSchemaVersion\":\"sandbox_create_v1\","
                + "\"codeHash\":\"" + SHA256_PLACEHOLDER + "\","
                + "\"immutableDatasetSnapshotDigest\":\"" + SHA256_PLACEHOLDER + "\","
                + "\"librariesDigest\":\"" + SHA256_PLACEHOLDER + "\","
                + "\"sandboxOptionsDigest\":\"" + SHA256_PLACEHOLDER + "\","
                + "\"datasetId\":\"ds-1\",\"files\":[]";
        // durableCreateRequestJson 打印的是紧凑 JSON 对象，最后一个字符就是收尾的 '}'。
        return newFormJson.substring(0, newFormJson.length() - 1) + "," + removedKeys + "}";
    }

    @Test
    void defaultJsonParsingStillRejectsTheRemovedLegacyKeys() {
        // 对照断言：默认 JsonFormat 遇到旧键会直接抛异常。这证明 parseStoredCreateRequest
        // 里的 ignoringUnknownFields 不是锦上添花，而是崩溃恢复能重放旧证明的唯一出路——
        // 不容忍就会把本该重放的成员当成「没有可信请求」去走取消墓碑。
        ExecuteRequest.Builder builder = ExecuteRequest.newBuilder();
        assertThrows(InvalidProtocolBufferException.class,
                () -> JsonFormat.parser().merge(oldFormStoredJson(), builder));
    }

    @Test
    void oldFormStoredJsonStillMatchesIdentityAndReplaysToTheNewForm() {
        CanonicalSandboxCreateSpec spec = spec();
        String fingerprint = spec.requestFingerprint();
        String oldFormJson = oldFormStoredJson();

        // 崩溃恢复的身份核对：操作号与请求指纹都对得上，这个成员才允许原样重放。
        assertThat(adapter.durableIdentityMatches(oldFormJson, OPERATION_ID, fingerprint))
                .as("旧形态 JSON 丢掉未知键之后，操作号与指纹必须核对通过，崩溃恢复才能重放")
                .isTrue();
        // 指纹属于别的调用：核对必须拒绝，不能把别人的成员重放出来。
        assertThat(adapter.durableIdentityMatches(oldFormJson, OPERATION_ID, "sha256:" + "b".repeat(64)))
                .as("指纹对不上的冻存请求不能当成这次调用的身份")
                .isFalse();

        // 丢掉 13 个未知键之后，重放出来的请求必须与派发时的请求完全相等：
        // 保留字段在新旧 JSON 里键名与值一一对应，所以一个字段都不会少、也不会变。
        ExecuteRequest replayed = adapter.parseStoredCreateRequest(oldFormJson);
        assertThat(replayed).as("旧 JSON 重放出的请求应与派发时的请求完全相等").isEqualTo(dispatchedRequest());
        assertThat(replayed.getOperationId()).isEqualTo(OPERATION_ID);
        assertThat(replayed.getRequestFingerprint()).isEqualTo(fingerprint);
        assertThat(replayed.getResourceClass()).isEqualTo("STANDARD");
        assertThat(replayed.getMemoryLimitBytes()).isEqualTo(1024L);

        // 恢复注入给模型看的载荷预览：旧的 28 字段 JSON 也必须能解出代码原文。
        assertThat(adapter.payloadPreview(oldFormJson)).isEqualTo("print('ok')");
    }

    @Test
    void dispatchedRequestJsonCarriesNoRemovedLegacyKeys() {
        String json = adapter.durableCreateRequestJson(dispatchedRequest());
        List<String> removedKeys = List.of("datasetId", "files", "estimatedRows", "estimatedBytes",
                "fileCount", "capacityUnits", "timeoutMillis", "runtimeEnvironmentVersion",
                "canonicalSpecSchemaVersion", "codeHash", "immutableDatasetSnapshotDigest",
                "librariesDigest", "sandboxOptionsDigest");
        for (String removedKey : removedKeys) {
            assertThat(json)
                    .as("派发出去的请求 JSON 不应再带已删除的键 " + removedKey)
                    .doesNotContain("\"" + removedKey + "\":");
        }
    }
}
