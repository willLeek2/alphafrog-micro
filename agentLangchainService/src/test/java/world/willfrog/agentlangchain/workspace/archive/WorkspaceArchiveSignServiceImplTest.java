package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.agent.idl.SignWorkspaceArchiveGetRequest;
import world.willfrog.alphafrogmicro.agent.idl.SignWorkspaceArchiveGetResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceArchiveSignServiceImplTest {

    private final WorkspaceArchiveSignServiceImpl service =
            new WorkspaceArchiveSignServiceImpl(new ObjectMapper());

    @BeforeEach
    void bindOss() {
        ReflectionTestUtils.setField(service, "ossEndpoint",
                "https://oss-cn-beijing-internal.aliyuncs.com");
        ReflectionTestUtils.setField(service, "ossBucket", "alphafrog-v3-prod");
        ReflectionTestUtils.setField(service, "ossAccessKeyId", "id");
        ReflectionTestUtils.setField(service, "ossAccessKeySecret", "secret");
        ReflectionTestUtils.setField(service, "signedUrlTtlSeconds", 900L);
    }

    @Test
    void signGetReturnsUrlForAllowedPrefix() {
        SignWorkspaceArchiveGetResponse response = service.signGet(
                SignWorkspaceArchiveGetRequest.newBuilder()
                        .setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz")
                        .build());
        assertFalse(response.getUrl().isBlank());
        assertTrue(response.getUrl().contains("Signature="));
        assertFalse(response.getExpiresAt().isBlank());
        assertEquals("", response.getError());
    }

    @Test
    void signGetReturnsOssUnconfiguredWhenKeysMissing() {
        ReflectionTestUtils.setField(service, "ossAccessKeySecret", "");
        SignWorkspaceArchiveGetResponse response = service.signGet(
                SignWorkspaceArchiveGetRequest.newBuilder()
                        .setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz")
                        .build());
        assertEquals(WorkspaceArchiveSignServiceImpl.ERROR_OSS_UNCONFIGURED, response.getError());
        assertEquals("", response.getUrl());
    }

    @Test
    void signGetRejectsObjectKeyOutsidePrefix() {
        SignWorkspaceArchiveGetResponse response = service.signGet(
                SignWorkspaceArchiveGetRequest.newBuilder()
                        .setObjectKey("other-prefix/run-1/v.tgz")
                        .build());
        assertEquals(WorkspaceArchiveSignServiceImpl.ERROR_INVALID_OBJECT_KEY, response.getError());
        assertEquals("", response.getUrl());
    }
}
