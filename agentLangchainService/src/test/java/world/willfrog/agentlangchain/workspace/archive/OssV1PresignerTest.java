package world.willfrog.agentlangchain.workspace.archive;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OssV1PresignerTest {

    private static final Instant EXPIRES = Instant.parse("2026-12-19T14:00:00Z");
    private static final String ALLOWED_KEY = "alphafrog-sandbox-v1/run-1/v1.tgz";

    @Test
    void signsPutGetAndDeleteUrls() {
        String put = OssV1Presigner.sign(
                OssV1Presigner.Permission.PUT,
                "oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        assertThat(put).startsWith(
                "https://alphafrog-v3-prod.oss-cn-beijing-internal.aliyuncs.com/" + ALLOWED_KEY);
        assertThat(put).contains("OSSAccessKeyId=id");
        assertThat(put).contains("Expires=" + EXPIRES.getEpochSecond());
        assertThat(put).contains("Signature=");

        String get = OssV1Presigner.sign(
                OssV1Presigner.Permission.GET,
                "https://oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        String del = OssV1Presigner.sign(
                OssV1Presigner.Permission.DELETE,
                "oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        assertThat(get).contains("Signature=");
        assertThat(del).contains("Signature=");
        assertThat(put).isNotEqualTo(get);
        assertThat(get).isNotEqualTo(del);
    }

    @Test
    void signsAllowedSandboxPrefixKey() {
        String signed = OssV1Presigner.sign(
                OssV1Presigner.Permission.PUT,
                "oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        assertThat(signed).contains("/" + ALLOWED_KEY + "?");
        assertThat(signed).contains("Signature=");
    }

    @Test
    void rejectsKeysOutsideSandboxPrefix() {
        String[] rejected = {
                "alphafrog-rag/doc.md",
                "alphafrog-sandbox-v1-evil/x.tgz",
                "../alphafrog-sandbox-v1/x.tgz",
                "alphafrog-sandbox-v1/../rag/x.tgz",
                "",
                "/alphafrog-sandbox-v1/x.tgz"
        };
        for (String key : rejected) {
            assertThatThrownBy(() -> OssV1Presigner.sign(
                    OssV1Presigner.Permission.DELETE,
                    "oss-cn-beijing-internal.aliyuncs.com",
                    "alphafrog-v3-prod",
                    key,
                    "id",
                    "secret",
                    EXPIRES))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void hmacIsStable() {
        String signature = OssV1Presigner.hmacSha1("secret", "PUT\n\n\n100\n/bucket/key");
        assertThat(signature).isEqualTo(OssV1Presigner.hmacSha1("secret", "PUT\n\n\n100\n/bucket/key"));
        assertThat(signature).isNotBlank();
    }
}
