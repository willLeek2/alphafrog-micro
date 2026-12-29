package world.willfrog.agentlangchain.form;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.form.SkillCatalogDigestProvider;
import world.willfrog.alphafrogmicro.sandbox.idl.GetSkillCatalogDigestReply;
import world.willfrog.alphafrogmicro.sandbox.idl.GetSkillCatalogDigestRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileError;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DubboSkillCatalogDigestProviderTest {

    @Test
    void availableDigestIsCachedForSixtySeconds() {
        PythonSandboxService sandbox = mock(PythonSandboxService.class);
        when(sandbox.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class)))
                .thenReturn(GetSkillCatalogDigestReply.newBuilder()
                        .setConfigured(true)
                        .setDigest("sha256:abc")
                        .setFileCount(3)
                        .setTotalBytes(100)
                        .build());
        DubboSkillCatalogDigestProvider provider = provider(sandbox);
        AtomicLong now = new AtomicLong(1_000L);
        provider.setClock(now::get);

        SkillCatalogDigestProvider.Digest first = provider.currentDigest();
        now.set(60_999L);
        SkillCatalogDigestProvider.Digest cached = provider.currentDigest();

        assertEquals("sha256:abc", first.digest());
        assertEquals("", first.error());
        assertEquals("sha256:abc", cached.digest());
        verify(sandbox, times(1)).getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class));

        now.set(61_000L);
        provider.currentDigest();
        verify(sandbox, times(2)).getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class));
    }

    @Test
    void errorReplyReturnsEmptyDigestWithReason() {
        PythonSandboxService sandbox = mock(PythonSandboxService.class);
        when(sandbox.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class)))
                .thenReturn(GetSkillCatalogDigestReply.newBuilder()
                        .setError(SandboxFileError.newBuilder()
                                .setCode("INVALID_ARGUMENT")
                                .setMessage("技能根不可读")
                                .build())
                        .build());
        DubboSkillCatalogDigestProvider provider = provider(sandbox);

        SkillCatalogDigestProvider.Digest digest = provider.currentDigest();

        assertEquals("", digest.digest());
        assertTrue(digest.error().contains("技能根不可读"));
    }

    @Test
    void unconfiguredSkillRootAndExceptionDoNotThrow() {
        PythonSandboxService sandbox = mock(PythonSandboxService.class);
        when(sandbox.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class)))
                .thenReturn(GetSkillCatalogDigestReply.newBuilder().setConfigured(false).build());
        DubboSkillCatalogDigestProvider provider = provider(sandbox);
        SkillCatalogDigestProvider.Digest unconfigured = provider.currentDigest();
        assertEquals("", unconfigured.digest());
        assertTrue(unconfigured.error().contains("技能根未配置"));

        PythonSandboxService failing = mock(PythonSandboxService.class);
        when(failing.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class)))
                .thenThrow(new IllegalStateException("超时"));
        DubboSkillCatalogDigestProvider failureProvider = provider(failing);
        SkillCatalogDigestProvider.Digest failed = failureProvider.currentDigest();
        assertEquals("", failed.digest());
        assertTrue(failed.error().contains("超时"));
    }

    @Test
    void missingSandboxReturnsUnavailable() {
        DubboSkillCatalogDigestProvider provider = new DubboSkillCatalogDigestProvider();

        SkillCatalogDigestProvider.Digest digest = provider.currentDigest();

        assertEquals("", digest.digest());
        assertTrue(digest.error().contains("未装配"));
    }

    private static DubboSkillCatalogDigestProvider provider(PythonSandboxService sandbox) {
        DubboSkillCatalogDigestProvider provider = new DubboSkillCatalogDigestProvider();
        ReflectionTestUtils.setField(provider, "pythonSandboxService", sandbox);
        return provider;
    }
}
