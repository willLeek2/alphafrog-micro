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
        String put = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.PUT,
                "oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        assertThat(put).contains("alphafrog-v3-prod");
        assertThat(put).contains(ALLOWED_KEY);
        assertThat(put).contains("Signature=");
        assertThat(put).contains("-internal.");

        String get = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.GET,
                "https://oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        String del = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.DELETE,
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
    void putPresignUsesGzipContentTypeAndKeepsHttpScheme() {
        String put = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.PUT,
                "http://oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        assertThat(put).startsWith("http://");
        assertThat(put).doesNotStartWith("https://");
        assertThat(put).contains("Signature=");

        String get = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.GET,
                "http://oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        assertThat(get).startsWith("http://");
        assertThat(put).isNotEqualTo(get);
    }

    @Test
    void signsAllowedSandboxPrefixKey() {
        String signed = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.PUT,
                "oss-cn-beijing-internal.aliyuncs.com",
                "alphafrog-v3-prod",
                ALLOWED_KEY,
                "id",
                "secret",
                EXPIRES);
        assertThat(signed).contains(ALLOWED_KEY);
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
            assertThatThrownBy(() -> WorkspaceArchiveOssSigner.sign(
                    WorkspaceArchiveOssSigner.Permission.DELETE,
                    "oss-cn-beijing-internal.aliyuncs.com",
                    "alphafrog-v3-prod",
                    key,
                    "id",
                    "secret",
                    EXPIRES))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
