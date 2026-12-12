package world.willfrog.agentlangchain.acceptance;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 按 Run 找预置数据：编号从请求上下文读，泳道代际两边一致，查回来还要现在能用。
 */
class AcceptanceFixtureResolverTest {

    private static final String LANE = "beta-lane-0910";
    private static final String GENERATION = "gen-" + "a".repeat(64);

    private final AcceptanceFixtureStore store = mock(AcceptanceFixtureStore.class);
    private final DeploymentIdentityProvider identityProvider = mock(DeploymentIdentityProvider.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AcceptanceFixtureResolver resolver =
            new AcceptanceFixtureResolver(store, identityProvider, objectMapper);

    @Test
    void aFixtureRunResolvesToItsRow() throws Exception {
        when(identityProvider.current()).thenReturn(new DeploymentIdentity(LANE, GENERATION));
        when(store.find(LANE, GENERATION, "fx-1"))
                .thenReturn(Optional.of(row(true, OffsetDateTime.now().plusHours(1))));

        AcceptanceFixtureRow resolved = resolver.resolve(fixtureRun("fx-1")).orElseThrow();

        assertThat(resolved.fixtureId()).isEqualTo("fx-1");
        assertThat(resolved.scenarioId()).isEqualTo("scenario-a");
    }

    @Test
    void theFixtureIdIsReadFromTheRequestContextNotTheWholeExt() throws Exception {
        when(identityProvider.current()).thenReturn(new DeploymentIdentity(LANE, GENERATION));
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setDeploymentId(LANE);
        run.setDeploymentGenerationId(GENERATION);
        // 编号写在 ext 顶层不算数：创建时只把请求上下文原样存进 context_json，读取口径与创建那道门一致。
        run.setExt(objectMapper.writeValueAsString(Map.of(
                "acceptanceFixtureId", "fx-1",
                "context_json", "{\"execution_mode\":\"DAG\"}")));

        assertThat(resolver.resolve(run)).isEmpty();
        verifyNoInteractions(store);
    }

    @Test
    void anOrdinaryRunNeverTouchesTheStore() throws Exception {
        assertThat(resolver.resolve(ordinaryRun("{\"execution_mode\":\"DAG\"}"))).isEmpty();

        verifyNoInteractions(store);
        verifyNoInteractions(identityProvider);
    }

    @Test
    void aRunFromAnotherGenerationIsRefused() throws Exception {
        when(identityProvider.current()).thenReturn(new DeploymentIdentity(LANE, GENERATION));
        AgentRun run = fixtureRun("fx-1");
        run.setDeploymentGenerationId("gen-" + "b".repeat(64));

        assertThatThrownBy(() -> resolver.resolve(run))
                .isInstanceOf(AcceptanceFixtureExecutionException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_lane_mismatch"));
    }

    @Test
    void aRunOnTheSameLaneAndGenerationResolvesButAnotherLaneIsRefused() throws Exception {
        when(identityProvider.current())
                .thenReturn(new DeploymentIdentity(LANE, GENERATION, "lane-a"));
        when(store.find(LANE, GENERATION, "fx-1"))
                .thenReturn(Optional.of(row(true, OffsetDateTime.now().plusHours(1))));

        AgentRun sameLane = fixtureRun("fx-1");
        sameLane.setLaneTag("lane-a");
        assertThat(resolver.resolve(sameLane)).isPresent();

        AgentRun otherLane = fixtureRun("fx-1");
        otherLane.setLaneTag("lane-b");
        assertThatThrownBy(() -> resolver.resolve(otherLane))
                .isInstanceOf(AcceptanceFixtureExecutionException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_lane_mismatch"));
    }

    @Test
    void aFixtureThatIsNotThereOrNotUsableIsRefused() throws Exception {
        when(identityProvider.current()).thenReturn(new DeploymentIdentity(LANE, GENERATION));

        when(store.find(LANE, GENERATION, "fx-1")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> resolver.resolve(fixtureRun("fx-1")))
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_not_found"));

        when(store.find(LANE, GENERATION, "fx-1"))
                .thenReturn(Optional.of(row(false, OffsetDateTime.now().plusHours(1))));
        assertThatThrownBy(() -> resolver.resolve(fixtureRun("fx-1")))
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_not_enabled"));

        when(store.find(LANE, GENERATION, "fx-1"))
                .thenReturn(Optional.of(row(true, OffsetDateTime.now().minusSeconds(1))));
        assertThatThrownBy(() -> resolver.resolve(fixtureRun("fx-1")))
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_expired"));
    }

    @Test
    void aContextThatMentionsTheFixtureButCannotBeReadIsRefused() throws Exception {
        when(identityProvider.current()).thenReturn(new DeploymentIdentity(LANE, GENERATION));

        assertThatThrownBy(() -> resolver.resolve(ordinaryRun("{\"acceptanceFixtureId\":")))
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_invalid"));
        assertThatThrownBy(() -> resolver.resolve(ordinaryRun("\"acceptanceFixtureId\"")))
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_invalid"));
        assertThatThrownBy(() -> resolver.resolve(ordinaryRun("{\"acceptanceFixtureId\":\"  \"}")))
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_invalid"));
        verifyNoInteractions(store);
    }

    /**
     * 上下文坏掉、连字段名都不完整时也拒绝，不看文本里有没有出现过这个词。
     *
     * <p>字段名被截断（{@code {"acceptanceFixture}）正是「靠字面判断」会猜错的那一类：猜错的代价是
     * 这条 Run 接上真实模型跑完，一次本该失败的验收看起来像跑过了。</p>
     */
    @Test
    void anUnreadableContextIsRefusedEvenWhenTheFieldNameIsCutOff() throws Exception {
        assertRefusedAsInvalid(ordinaryRun("{\"acceptanceFixture"));
        assertRefusedAsInvalid(ordinaryRun("{\"execution_mode\": \"DA"));
        assertRefusedAsInvalid(ordinaryRun("[1,2,3]"));

        // 读得出来、里面确实没有预置数据编号，才是普通 Run。
        assertThat(resolver.resolve(ordinaryRun("{\"execution_mode\":\"DAG\"}"))).isEmpty();
        verifyNoInteractions(store);
    }

    /**
     * ext 自己读不出来时不按普通 Run 放过去。
     *
     * <p>ext 里出现预置数据编号这个词、而 ext 读不回来（不是合法 JSON、不是对象、context_json 不是字符串），
     * 就判不出这条 Run 到底是不是预置数据 Run。判不出来还往下跑，一次本该跑预置数据的验收会悄悄连上真实模型，
     * 结果看起来像跑过了——所以这里当场拒绝，连预置数据表都不去查。</p>
     */
    @Test
    void anExtThatCannotBeReadIsRefusedInsteadOfRunningAgainstTheRealModel() {
        // ext 不是合法 JSON：预置数据编号在正文里出现过，但整条 ext 读不回来。
        assertRefusedAsInvalid(rawRun("run-1", "{\"context_json\":\"{\\\"acceptanceFixtureId\\\":\\\"fx-1\\\"}\""));
        // ext 是合法 JSON 但不是对象。
        assertRefusedAsInvalid(rawRun("run-2", "[\"acceptanceFixtureId\"]"));
        // ext 是对象，但 context_json 不是一个字符串（预置数据编号写不到它里面）。
        assertRefusedAsInvalid(rawRun("run-3", "{\"context_json\":{\"acceptanceFixtureId\":\"fx-1\"}}"));

        verifyNoInteractions(store);
        verifyNoInteractions(identityProvider);
    }

    private void assertRefusedAsInvalid(AgentRun run) {
        assertThatThrownBy(() -> resolver.resolve(run))
                .isInstanceOf(AcceptanceFixtureExecutionException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_fixture_invalid"));
    }

    /** ext 原样写进去，故意写坏，用来验证「读不回来时不放过去」。 */
    private AgentRun rawRun(String runId, String ext) {
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setUserId("7");
        run.setDeploymentId(LANE);
        run.setDeploymentGenerationId(GENERATION);
        run.setExt(ext);
        return run;
    }

    private AgentRun fixtureRun(String fixtureId) throws Exception {
        return ordinaryRun("{\"acceptanceFixtureId\":\"" + fixtureId + "\"}");
    }

    private AgentRun ordinaryRun(String contextJson) throws Exception {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("7");
        run.setDeploymentId(LANE);
        run.setDeploymentGenerationId(GENERATION);
        run.setExt(objectMapper.writeValueAsString(Map.of("context_json", contextJson)));
        return run;
    }

    @Test
    void aControlRunResolvesToItsRowOnTheSameLaneAndGeneration() throws Exception {
        when(identityProvider.current()).thenReturn(new DeploymentIdentity(LANE, GENERATION));
        when(store.find(LANE, GENERATION, "ctrl-1"))
                .thenReturn(Optional.of(row("ctrl-1", true, OffsetDateTime.now().plusHours(1))));

        AcceptanceFixtureRow resolved =
                resolver.resolveControl(ordinaryRun("{\"acceptanceControlId\":\"ctrl-1\"}")).orElseThrow();

        assertThat(resolved.fixtureId()).isEqualTo("ctrl-1");
        assertThat(resolved.scenarioId()).isEqualTo("scenario-a");
    }

    @Test
    void aControlRunFromAnotherLaneIsRefused() throws Exception {
        when(identityProvider.current())
                .thenReturn(new DeploymentIdentity(LANE, GENERATION, "lane-a"));
        AgentRun otherLane = ordinaryRun("{\"acceptanceControlId\":\"ctrl-1\"}");
        otherLane.setLaneTag("lane-b");
        otherLane.setDeploymentId(LANE);
        otherLane.setDeploymentGenerationId(GENERATION);

        assertThatThrownBy(() -> resolver.resolveControl(otherLane))
                .isInstanceOf(AcceptanceFixtureExecutionException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("acceptance_control_lane_mismatch"));
    }

    @Test
    void aControlRowThatIsNoLongerLiveCanStillBeReadBack() throws Exception {
        when(identityProvider.current()).thenReturn(new DeploymentIdentity(LANE, GENERATION));
        when(store.find(LANE, GENERATION, "ctrl-1"))
                .thenReturn(Optional.of(row("ctrl-1", false, OffsetDateTime.now().minusSeconds(1))));

        AcceptanceFixtureRow resolved = resolver.resolveControlIgnoringLiveness(
                ordinaryRun("{\"acceptanceControlId\":\"ctrl-1\"}")).orElseThrow();

        assertThat(resolved.fixtureId()).isEqualTo("ctrl-1");
        assertThat(resolved.enabled()).isFalse();
    }

    private static AcceptanceFixtureRow row(boolean enabled, OffsetDateTime expiresAt) {
        return row("fx-1", enabled, expiresAt);
    }

    private static AcceptanceFixtureRow row(String fixtureId, boolean enabled, OffsetDateTime expiresAt) {
        return new AcceptanceFixtureRow(fixtureId, "scenario-a", enabled,
                enabled ? OffsetDateTime.now().minusMinutes(5) : null, expiresAt,
                null, "{\"turns\":[{\"text\":\"计划\"}]}", null);
    }

    private static String code(Throwable error) {
        return ((AcceptanceFixtureExecutionException) error).code();
    }
}
