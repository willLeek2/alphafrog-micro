package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import world.willfrog.alphafrogmicro.agent.idl.DubboWorkspaceArchiveSignServiceTriple;
import world.willfrog.alphafrogmicro.agent.idl.SignWorkspaceArchiveGetRequest;
import world.willfrog.alphafrogmicro.agent.idl.SignWorkspaceArchiveGetResponse;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.time.Instant;

/**
 * 管理员阅读链接的 GET 签发入口。对象存储密钥留在 langchain，前端只拿到短期 URL。
 */
@DubboService(group = "langchain")
@ConditionalOnExpression("${agent.langchain.provider.enabled:false}")
@RequiredArgsConstructor
@Slf4j
public class WorkspaceArchiveSignServiceImpl
        extends DubboWorkspaceArchiveSignServiceTriple.WorkspaceArchiveSignServiceImplBase {

    static final String ERROR_OSS_UNCONFIGURED = "oss-unconfigured";
    static final String ERROR_INVALID_OBJECT_KEY = "invalid-object-key";

    private final ObjectMapper objectMapper;

    @Value("${agent.workspace.archive.oss-endpoint:}")
    private String ossEndpoint = "";
    @Value("${agent.workspace.archive.oss-bucket:}")
    private String ossBucket = "";
    @Value("${agent.workspace.archive.oss-access-key-id:}")
    private String ossAccessKeyId = "";
    @Value("${agent.workspace.archive.oss-access-key-secret:}")
    private String ossAccessKeySecret = "";
    @Value("${agent.workspace.archive.signed-url-ttl-seconds:900}")
    private long signedUrlTtlSeconds = WorkspaceArchiveOssSigner.DEFAULT_SIGNED_URL_TTL_SECONDS;

    @Autowired(required = false)
    private NacosMemoryConfigs nacosMemoryConfigs;

    @Override
    public SignWorkspaceArchiveGetResponse signGet(SignWorkspaceArchiveGetRequest request) {
        if (request == null || request.getObjectKey().isBlank()) {
            return SignWorkspaceArchiveGetResponse.newBuilder()
                    .setError(ERROR_INVALID_OBJECT_KEY)
                    .build();
        }
        if (ossEndpoint.isBlank() || ossBucket.isBlank()
                || ossAccessKeyId.isBlank() || ossAccessKeySecret.isBlank()) {
            return SignWorkspaceArchiveGetResponse.newBuilder()
                    .setError(ERROR_OSS_UNCONFIGURED)
                    .build();
        }
        try {
            Instant expiresAt = Instant.now().plusSeconds(
                    WorkspaceArchiveSignedUrlTtl.effective(
                            signedUrlTtlSeconds, nacosMemoryConfigs, objectMapper));
            String url = WorkspaceArchiveOssSigner.sign(
                    WorkspaceArchiveOssSigner.Permission.GET,
                    ossEndpoint, ossBucket, request.getObjectKey(),
                    ossAccessKeyId, ossAccessKeySecret, expiresAt);
            return SignWorkspaceArchiveGetResponse.newBuilder()
                    .setUrl(url)
                    .setExpiresAt(expiresAt.toString())
                    .build();
        } catch (IllegalArgumentException rejected) {
            log.error("拒绝签发越出允许前缀的归档阅读链接: objectKey={}", request.getObjectKey());
            return SignWorkspaceArchiveGetResponse.newBuilder()
                    .setError(ERROR_INVALID_OBJECT_KEY)
                    .build();
        }
    }
}
