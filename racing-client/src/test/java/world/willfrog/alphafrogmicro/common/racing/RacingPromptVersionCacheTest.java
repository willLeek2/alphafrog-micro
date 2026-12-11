package world.willfrog.alphafrogmicro.common.racing;

import java.util.Map;
import org.junit.jupiter.api.Test;
import world.willfrog.racing.idl.PromptBodyType;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSetVersion;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptVersion;
import world.willfrog.racing.idl.PromptVersionRef;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RacingPromptVersionCacheTest {
    @Test
    void versionWritePastLimitEvictsLeastRecentlyUsed() {
        RacingPromptVersionCache cache = new RacingPromptVersionCache(2, 2);
        PromptVersion first = promptVersion("p1", 1, "one");
        PromptVersion second = promptVersion("p2", 1, "two");
        PromptVersion third = promptVersion("p3", 1, "three");
        cache.putVersion(first);
        cache.putVersion(second);
        cache.putVersion(third);
        assertEquals(2, cache.versionSize());
        assertNull(cache.version(first.getReference()));
        assertSame(second, cache.version(second.getReference()));
        assertSame(third, cache.version(third.getReference()));
    }

    @Test
    void versionGetRefreshesRecencyBeforeEviction() {
        RacingPromptVersionCache cache = new RacingPromptVersionCache(2, 2);
        PromptVersion first = promptVersion("p1", 1, "one");
        PromptVersion second = promptVersion("p2", 1, "two");
        PromptVersion third = promptVersion("p3", 1, "three");
        cache.putVersion(first);
        cache.putVersion(second);
        assertSame(first, cache.version(first.getReference()));
        cache.putVersion(third);
        assertEquals(2, cache.versionSize());
        assertSame(first, cache.version(first.getReference()));
        assertNull(cache.version(second.getReference()));
        assertSame(third, cache.version(third.getReference()));
    }

    @Test
    void versionHitReturnsSameImmutableInstance() {
        RacingPromptVersionCache cache = new RacingPromptVersionCache(2, 2);
        PromptVersion stored = promptVersion("p1", 1, "one");
        cache.putVersion(stored);
        PromptVersion firstRead = cache.version(stored.getReference());
        PromptVersion secondRead = cache.version(stored.getReference());
        assertSame(stored, firstRead);
        assertSame(stored, secondRead);
        assertEquals("one", firstRead.getBody());
    }

    @Test
    void setWritePastLimitEvictsLeastRecentlyUsed() {
        RacingPromptVersionCache cache = new RacingPromptVersionCache(2, 2);
        PromptSetVersion first = promptSet("s1", 1);
        PromptSetVersion second = promptSet("s2", 1);
        PromptSetVersion third = promptSet("s3", 1);
        cache.putSet(first);
        cache.putSet(second);
        cache.putSet(third);
        assertEquals(2, cache.setSize());
        assertNull(cache.set(first.getReference()));
        assertSame(second, cache.set(second.getReference()));
        assertSame(third, cache.set(third.getReference()));
    }

    @Test
    void defaultLimitsMatchPublishedValues() {
        RacingPromptVersionCache cache = new RacingPromptVersionCache();
        assertEquals(256, cache.setMaxEntries());
        assertEquals(1024, cache.versionMaxEntries());
    }

    @Test
    void fromEnvironmentFallsBackWhenMissingOrNotPositiveInteger() {
        RacingPromptVersionCache missing = RacingPromptVersionCache.fromEnvironment(key -> null);
        assertEquals(256, missing.setMaxEntries());
        assertEquals(1024, missing.versionMaxEntries());
        RacingPromptVersionCache invalid = RacingPromptVersionCache.fromEnvironment(Map.of(
                RacingPromptVersionCache.SET_MAX_PROPERTY, "0",
                RacingPromptVersionCache.VERSION_MAX_PROPERTY, "abc")::get);
        assertEquals(256, invalid.setMaxEntries());
        assertEquals(1024, invalid.versionMaxEntries());
        RacingPromptVersionCache blank = RacingPromptVersionCache.fromEnvironment(Map.of(
                RacingPromptVersionCache.SET_MAX_PROPERTY, "  ",
                RacingPromptVersionCache.VERSION_MAX_PROPERTY, "-3")::get);
        assertEquals(256, blank.setMaxEntries());
        assertEquals(1024, blank.versionMaxEntries());
    }

    @Test
    void fromEnvironmentAcceptsPositiveLimits() {
        RacingPromptVersionCache cache = RacingPromptVersionCache.fromEnvironment(Map.of(
                RacingPromptVersionCache.SET_MAX_PROPERTY, " 4 ",
                RacingPromptVersionCache.VERSION_MAX_PROPERTY, "5")::get);
        assertEquals(4, cache.setMaxEntries());
        assertEquals(5, cache.versionMaxEntries());
    }

    @Test
    void constructorRejectsNonPositiveLimits() {
        assertThrows(IllegalArgumentException.class, () -> new RacingPromptVersionCache(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new RacingPromptVersionCache(1, 0));
    }

    private static PromptVersion promptVersion(String promptId, long version, String body) {
        return PromptVersion.newBuilder()
                .setReference(PromptVersionRef.newBuilder().setScope(scope()).setPromptId(promptId).setVersion(version))
                .setPurpose("SYSTEM")
                .setBodyType(PromptBodyType.PROMPT_BODY_FIXED)
                .setBody(body)
                .build();
    }

    private static PromptSetVersion promptSet(String setId, long version) {
        return PromptSetVersion.newBuilder()
                .setReference(PromptSetVersionRef.newBuilder().setScope(scope()).setPromptSetId(setId).setVersion(version))
                .build();
    }

    private static PromptScope scope() {
        return PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
    }
}
