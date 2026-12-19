package world.willfrog.agentlangchain.workspace.archive;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OssV1PresignerTest {

    @Test
    void signsPutGetAndDeleteUrls() {
        Instant expires = Instant.parse("2026-12-19T14:00:00Z");
        String put = OssV1Presigner.sign(
                OssV1Presigner.Permission.PUT,
                "oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                "archive/run-1/v1.tgz",
                "id",
                "secret",
                expires);
        assertThat(put).startsWith("https://alphafrog-v3-prod.oss-cn-beijing-internal.aliyuncs.com/archive/run-1/v1.tgz");
        assertThat(put).contains("OSSAccessKeyId=id");
        assertThat(put).contains("Expires=" + expires.getEpochSecond());
        assertThat(put).contains("Signature=");

        String get = OssV1Presigner.sign(
                OssV1Presigner.Permission.GET,
                "https://oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                "archive/run-1/v1.tgz",
                "id",
                "secret",
                expires);
        String del = OssV1Presigner.sign(
                OssV1Presigner.Permission.DELETE,
                "oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                "archive/run-1/v1.tgz",
                "id",
                "secret",
                expires);
        assertThat(get).contains("Signature=");
        assertThat(del).contains("Signature=");
        assertThat(put).isNotEqualTo(get);
        assertThat(get).isNotEqualTo(del);
    }

    @Test
    void hmacIsStable() {
        String signature = OssV1Presigner.hmacSha1("secret", "PUT\n\n\n100\n/bucket/key");
        assertThat(signature).isEqualTo(OssV1Presigner.hmacSha1("secret", "PUT\n\n\n100\n/bucket/key"));
        assertThat(signature).isNotBlank();
    }
}
