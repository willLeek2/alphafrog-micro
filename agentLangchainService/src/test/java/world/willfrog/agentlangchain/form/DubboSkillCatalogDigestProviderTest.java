package world.willfrog.agentlangchain.form;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.form.SkillCatalogDigestProvider;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.alphafrogmicro.sandbox.idl.GetSkillCatalogDigestReply;
import world.willfrog.alphafrogmicro.sandbox.idl.GetSkillCatalogDigestRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileError;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DubboSkillCatalogDigestProviderTest {

    @AfterEach
    void resetLaneContext() {
        LaneContext.clear();
        MDC.clear();
    }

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

        SkillCatalogDigestProvider.Digest first = provider.currentDigest(null);
        now.set(60_999L);
        SkillCatalogDigestProvider.Digest cached = provider.currentDigest(null);

        assertEquals("sha256:abc", first.digest());
        assertEquals("", first.error());
        assertEquals("sha256:abc", cached.digest());
        verify(sandbox, times(1)).getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class));

        now.set(61_000L);
        provider.currentDigest(null);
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

        SkillCatalogDigestProvider.Digest digest = provider.currentDigest(null);

        assertEquals("", digest.digest());
        assertTrue(digest.error().contains("技能根不可读"));
    }

    @Test
    void unconfiguredSkillRootAndExceptionDoNotThrow() {
        PythonSandboxService sandbox = mock(PythonSandboxService.class);
        when(sandbox.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class)))
                .thenReturn(GetSkillCatalogDigestReply.newBuilder().setConfigured(false).build());
        DubboSkillCatalogDigestProvider provider = provider(sandbox);
        SkillCatalogDigestProvider.Digest unconfigured = provider.currentDigest(null);
        assertEquals("", unconfigured.digest());
        assertTrue(unconfigured.error().contains("技能根未配置"));

        PythonSandboxService failing = mock(PythonSandboxService.class);
        when(failing.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class)))
                .thenThrow(new IllegalStateException("超时"));
        DubboSkillCatalogDigestProvider failureProvider = provider(failing);
        SkillCatalogDigestProvider.Digest failed = failureProvider.currentDigest(null);
        assertEquals("", failed.digest());
        assertTrue(failed.error().contains("超时"));
    }

    @Test
    void missingSandboxReturnsUnavailable() {
        DubboSkillCatalogDigestProvider provider = new DubboSkillCatalogDigestProvider();

        SkillCatalogDigestProvider.Digest digest = provider.currentDigest(null);

        assertEquals("", digest.digest());
        assertTrue(digest.error().contains("未装配"));
    }

    @Test
    void fetchRunsWithRequestedLaneTagAndRestoresPreviousScope() {
        PythonSandboxService sandbox = mock(PythonSandboxService.class);
        AtomicReference<String> observedScope = new AtomicReference<>();
        AtomicReference<String> observedMdc = new AtomicReference<>();
        when(sandbox.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class))).thenAnswer(invocation -> {
            observedScope.set(LaneContext.trafficScopeId());
            observedMdc.set(MDC.get(LaneContext.MDC_LANE_TAG));
            return GetSkillCatalogDigestReply.newBuilder()
                    .setConfigured(true)
                    .setDigest("sha256:lane")
                    .build();
        });
        DubboSkillCatalogDigestProvider provider = provider(sandbox);
        LaneContext.setTrafficScopeId("outer-lane");
        MDC.put(LaneContext.MDC_LANE_TAG, "outer-lane");

        SkillCatalogDigestProvider.Digest digest = provider.currentDigest("v18-p01a");

        assertEquals("sha256:lane", digest.digest());
        assertEquals("v18-p01a", observedScope.get());
        assertEquals("v18-p01a", observedMdc.get());
        assertEquals("outer-lane", LaneContext.trafficScopeId());
        assertEquals("outer-lane", MDC.get(LaneContext.MDC_LANE_TAG));
    }

    @Test
    void failedFetchRestoresPreviousScope() {
        PythonSandboxService sandbox = mock(PythonSandboxService.class);
        AtomicReference<String> observedScope = new AtomicReference<>();
        when(sandbox.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class))).thenAnswer(invocation -> {
            observedScope.set(LaneContext.trafficScopeId());
            throw new IllegalStateException("超时");
        });
        DubboSkillCatalogDigestProvider provider = provider(sandbox);
        LaneContext.setTrafficScopeId("outer-lane");

        SkillCatalogDigestProvider.Digest failed = provider.currentDigest("v18-p01a");

        assertEquals("v18-p01a", observedScope.get());
        assertEquals("", failed.digest());
        assertTrue(failed.error().contains("超时"));
        assertEquals("outer-lane", LaneContext.trafficScopeId());
    }

    @Test
    void cacheIsSeparatedByLaneTag() {
        PythonSandboxService sandbox = mock(PythonSandboxService.class);
        when(sandbox.getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class)))
                .thenAnswer(invocation -> GetSkillCatalogDigestReply.newBuilder()
                        .setConfigured(true)
                        .setDigest("sha256:" + LaneContext.trafficScopeId())
                        .build());
        DubboSkillCatalogDigestProvider provider = provider(sandbox);

        assertEquals("sha256:lane-a", provider.currentDigest("lane-a").digest());
        assertEquals("sha256:lane-a", provider.currentDigest("lane-a").digest());
        verify(sandbox, times(1)).getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class));
        assertEquals("sha256:lane-b", provider.currentDigest("lane-b").digest());
        assertEquals("sha256:null", provider.currentDigest(null).digest());
        verify(sandbox, times(3)).getSkillCatalogDigest(any(GetSkillCatalogDigestRequest.class));
    }

    @Test
    void missingSandboxReturnsUnavailableWithLaneTag() {
        DubboSkillCatalogDigestProvider provider = new DubboSkillCatalogDigestProvider();

        SkillCatalogDigestProvider.Digest digest = provider.currentDigest("v18-p01a");

        assertEquals("", digest.digest());
        assertTrue(digest.error().contains("未装配"));
        assertNull(LaneContext.trafficScopeId());
    }

    private static DubboSkillCatalogDigestProvider provider(PythonSandboxService sandbox) {
        DubboSkillCatalogDigestProvider provider = new DubboSkillCatalogDigestProvider();
        ReflectionTestUtils.setField(provider, "pythonSandboxService", sandbox);
        return provider;
    }
}
