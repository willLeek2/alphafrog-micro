package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.experiment.ExperimentRunPreparation;
import world.willfrog.agent.platform.form.FormArchitecture;
import world.willfrog.agent.platform.form.FormExperimentCoordinator;
import world.willfrog.agent.platform.form.FormExperimentException;
import world.willfrog.agent.platform.form.FormExperimentRecord;
import world.willfrog.agent.platform.form.FormExperimentUsageReporter;
import world.willfrog.agent.platform.form.FreezeOutcome;
import world.willfrog.agent.platform.form.PendingRunEvent;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 根运行创建阶段（步骤 4 到步骤 8）的统一失败路径测试。
 *
 * <p>覆盖形态冻结协调器返回待追加事件、抛业务异常、写入失败、步骤 7 提示词准备失败、
 * 步骤 8 受理标记写入 0 行、以及关闭未受理运行本身抛错等场景：每个失败只关闭一次、只上报一次，
 * 待追加事件通过带固定去重键 {@code form-create:<runId>:<eventType>} 的 {@code appendOnce} 幂等追加。</p>
 *
 * <p>测试里用内存替身模拟 {@code eventMapper} 的写入与去重，以便断言同一条事件不会被写入第二次；
 * 协调器与上报器用 Mockito 替身，直接观察服务传给它们的冻结结果与调用次数。</p>
 */
@ExtendWith(MockitoExtension.class)
class AgentRunEventServiceFormCreateTest extends AgentRunEventServiceTestSupport {

    private static final String USER = "u-form-create";
    private static final String EVENT_FALLBACK = FormExperimentCoordinator.EVENT_FORM_FALLBACK;
    private static final String EVENT_EVALUATE_FAILED = FormExperimentCoordinator.EVENT_EVALUATE_FAILED;
    private static final String EVENT_PREPARATION_FAILED = "EXPERIMENT_PREPARATION_FAILED";

    private FormExperimentCoordinator coordinator;
    private FormExperimentUsageReporter reporter;
    private ExperimentRunPreparation preparation;

    /** 创建过程中插入并在后续步骤里读取的根运行（ext 会随确认写入而变化）。 */
    private AgentRun storedRun;
    /** 真正落库的事件（插入成功才记录），顺序与写入顺序一致。 */
    private final List<AgentRunEvent> allPersistedEvents = new ArrayList<>();
    /** 通过 insertOnce 新插入的事件（重复调用被去重跳过的不记录）。 */
    private final List<AgentRunEvent> onceInsertedEvents = new ArrayList<>();
    private final Map<String, AgentRunEvent> eventsBySeq = new HashMap<>();
    private final Map<String, AgentRunEvent> eventsByDedupeKey = new HashMap<>();
    private final AtomicInteger eventSeq = new AtomicInteger();

    @BeforeEach
    void setUpFormCreateHarness() {
        storedRun = null;
        allPersistedEvents.clear();
        onceInsertedEvents.clear();
        eventsBySeq.clear();
        eventsByDedupeKey.clear();
        eventSeq.set(0);

        coordinator = (FormExperimentCoordinator) ReflectionTestUtils.getField(service, "formExperimentCoordinator");
        reporter = (FormExperimentUsageReporter) ReflectionTestUtils.getField(service, "formExperimentUsageReporter");
        preparation = (ExperimentRunPreparation) ReflectionTestUtils.getField(service, "experimentRunPreparation");

        stubEventInfrastructure();
        stubRunAndLeaseInfrastructure();

        // 默认模拟步骤 5 写成功：把冻结记录合入内存 ext，供后续步骤与失败收尾判断是否走读库上报。
        lenient().when(coordinator.confirmFormExperiment(
                        anyString(), anyString(), anyString(), any(FreezeOutcome.class)))
                .thenAnswer(invocation -> {
                    FreezeOutcome outcome = invocation.getArgument(3);
                    writeFormExperimentIntoStoredRun(outcome);
                    return true;
                });
    }

    @Test
    void createRun_successPath_confirmsFormExperimentAndAppendsPendingEventsOnceWithFixedDedupeKey() {
        AtomicReference<FreezeOutcome> frozen = new AtomicReference<>();
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            FreezeOutcome outcome = pendingOutcome(runId, EVENT_FALLBACK, EVENT_EVALUATE_FAILED);
            frozen.set(outcome);
            return outcome;
        });

        AgentRunEventService.RunCreation creation = createRun();

        String runId = storedRun.getId();
        assertThat(creation.created()).isTrue();
        assertThat(creation.run()).isSameAs(storedRun);

        ArgumentCaptor<FreezeOutcome> outcomeCaptor = ArgumentCaptor.forClass(FreezeOutcome.class);
        verify(coordinator).confirmFormExperiment(eq(runId), eq(USER),
                org.mockito.ArgumentMatchers.<String>argThat(
                        binding -> binding != null && binding.contains(runId)),
                outcomeCaptor.capture());
        assertThat(outcomeCaptor.getValue()).isSameAs(frozen.get());

        verify(runMapper).markFormCreateAccepted(runId, USER);
        verify(runMapper, never()).markUnacceptedCreateFailed(anyString(), anyString(), anyString());
        verify(reporter, never()).reportRootSync(anyString());
        verify(reporter, never()).reportRootSync(anyString(), any(FreezeOutcome.class));

        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly(EVENT_FALLBACK, EVENT_EVALUATE_FAILED);
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_FALLBACK,
                        "form-create:" + runId + ":" + EVENT_EVALUATE_FAILED);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly("RUN_RECEIVED", EVENT_FALLBACK, EVENT_EVALUATE_FAILED);
    }

    @Test
    void createRun_step4FreezeThrowsWithReportableOutcome_closesOnceAndReportsExceptionOutcome() {
        AtomicReference<FormExperimentException> expectedFailure = new AtomicReference<>();
        AtomicReference<FreezeOutcome> carriedOutcome = new AtomicReference<>();
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            FreezeOutcome outcome = reportableOutcome(runId, List.of(
                    PendingRunEvent.of(runId, EVENT_FALLBACK, Map.of("run_id", runId))));
            carriedOutcome.set(outcome);
            FormExperimentException failure = new FormExperimentException(
                    FormExperimentCoordinator.FORM_CANDIDATE_INVALID,
                    "指定候选方案值非法，创建被拒绝：bad", outcome);
            expectedFailure.set(failure);
            throw failure;
        });

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(expectedFailure.get());
        verify(runMapper, times(1)).markUnacceptedCreateFailed(
                runId, USER, "指定候选方案值非法，创建被拒绝：bad");
        verify(runMapper, never()).markFormCreateAccepted(anyString(), anyString());
        verify(preparation, never()).ensurePrepared(anyString());

        ArgumentCaptor<FreezeOutcome> reported = ArgumentCaptor.forClass(FreezeOutcome.class);
        verify(reporter, times(1)).reportRootSync(eq(runId), reported.capture());
        assertThat(reported.getValue()).isSameAs(carriedOutcome.get());
        assertThat(reported.getValue().pendingEvents())
                .extracting(PendingRunEvent::eventType)
                .containsExactly(EVENT_FALLBACK);
        assertThat(reported.getValue().pendingEvents())
                .extracting(PendingRunEvent::dedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_FALLBACK);
        verify(reporter, never()).reportRootSync(anyString());

        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly(EVENT_FALLBACK);
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_FALLBACK);
        List<String> persistedDedupeKeys = allPersistedEvents.stream()
                .map(AgentRunEvent::getDedupeKey)
                .filter(Objects::nonNull)
                .toList();
        assertThat(persistedDedupeKeys).doesNotHaveDuplicates();
    }

    @Test
    void createRun_step4ExplicitRejection_closesOnceWithoutUsageReportOrFormEvents() {
        AtomicReference<FormExperimentException> rejected = new AtomicReference<>();
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            FormExperimentException failure = new FormExperimentException(
                    "PINNED_CANDIDATE_NOT_ALLOWED", "当前调用身份未获准指定候选方案");
            rejected.set(failure);
            throw failure;
        });

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(rejected.get());
        verify(coordinator, never()).confirmFormExperiment(
                anyString(), anyString(), anyString(), any(FreezeOutcome.class));
        verify(preparation, never()).ensurePrepared(anyString());
        verify(runMapper, times(1)).markUnacceptedCreateFailed(
                runId, USER, "当前调用身份未获准指定候选方案");
        verify(runMapper, never()).markFormCreateAccepted(anyString(), anyString());
        verify(reporter, never()).reportRootSync(anyString());
        verify(reporter, never()).reportRootSync(anyString(), any(FreezeOutcome.class));

        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly("RUN_RECEIVED", "RUN_ENQUEUE_FAILED");
    }

    @Test
    void createRun_step4UnexpectedRuntimeFailure_closesOnceWithoutUsageReport() {
        AtomicReference<RuntimeException> transportFailure = new AtomicReference<>();
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            RuntimeException failure = new IllegalStateException("Racing 传输超时");
            transportFailure.set(failure);
            throw failure;
        });

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(transportFailure.get());
        verify(runMapper, times(1)).markUnacceptedCreateFailed(runId, USER, "Racing 传输超时");
        verify(runMapper, never()).markFormCreateAccepted(anyString(), anyString());
        verify(reporter, never()).reportRootSync(anyString());
        verify(reporter, never()).reportRootSync(anyString(), any(FreezeOutcome.class));
    }

    @Test
    void createRun_step5ConfirmThrows_closesOnceReportsLocalOutcomeViaMemoryOverloadAndAppendsPendingEvents() {
        AtomicReference<FreezeOutcome> frozen = new AtomicReference<>();
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            FreezeOutcome outcome = reportableOutcome(runId, List.of(
                    PendingRunEvent.of(runId, EVENT_EVALUATE_FAILED, Map.of("run_id", runId))));
            frozen.set(outcome);
            return outcome;
        });
        RuntimeException writeFailure = new IllegalStateException("confirmFormExperiment 写库异常");
        when(coordinator.confirmFormExperiment(
                anyString(), anyString(), anyString(), any(FreezeOutcome.class)))
                .thenThrow(writeFailure);

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(writeFailure);
        verify(runMapper, times(1)).markUnacceptedCreateFailed(
                runId, USER, "confirmFormExperiment 写库异常");
        verify(runMapper, never()).markFormCreateAccepted(anyString(), anyString());
        verify(reporter, times(1)).reportRootSync(eq(runId), same(frozen.get()));
        verify(reporter, never()).reportRootSync(anyString());

        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly(EVENT_EVALUATE_FAILED);
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_EVALUATE_FAILED);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly("RUN_RECEIVED", "RUN_ENQUEUE_FAILED", EVENT_EVALUATE_FAILED);
    }

    @Test
    void createRun_step5ConfirmReturnsFalse_closesOnceReportsViaMemoryOverloadAndPropagatesFailure() {
        AtomicReference<FreezeOutcome> frozen = new AtomicReference<>();
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            FreezeOutcome outcome = reportableOutcome(runId, List.of(
                    PendingRunEvent.of(runId, EVENT_FALLBACK, Map.of("run_id", runId))));
            frozen.set(outcome);
            return outcome;
        });
        when(coordinator.confirmFormExperiment(
                anyString(), anyString(), anyString(), any(FreezeOutcome.class)))
                .thenReturn(false);

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        String expectedReason = "形态冻结记录写入失败，创建未完成: runId=" + runId;
        assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage(expectedReason);
        verify(runMapper, times(1)).markUnacceptedCreateFailed(runId, USER, expectedReason);
        verify(runMapper, never()).markFormCreateAccepted(anyString(), anyString());
        verify(reporter, times(1)).reportRootSync(eq(runId), same(frozen.get()));
        verify(reporter, never()).reportRootSync(anyString());
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_FALLBACK);
    }

    @Test
    void createRun_pendingEventAppendPartiallyFails_cleanupReappendIsIdempotentAndDoesNotDuplicate() {
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            return pendingOutcome(runId, EVENT_FALLBACK, EVENT_EVALUATE_FAILED);
        });
        RuntimeException partialFailure = new IllegalStateException("插入第二条待追加事件失败");
        AtomicBoolean failOnce = new AtomicBoolean(true);
        lenient().doAnswer(invocation -> {
            AgentRunEvent event = invocation.getArgument(0);
            if (EVENT_EVALUATE_FAILED.equals(event.getEventType()) && failOnce.compareAndSet(true, false)) {
                throw partialFailure;
            }
            return insertOnceInMemory(event);
        }).when(eventMapper).insertOnce(any());

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(partialFailure);
        verify(runMapper, times(1)).markUnacceptedCreateFailed(runId, USER, partialFailure.getMessage());
        // 步骤 5 已写入冻结记录，ext 已有 form_experiment，失败收尾走读库上报重载
        verify(reporter, times(1)).reportRootSync(runId);
        verify(reporter, never()).reportRootSync(anyString(), any(FreezeOutcome.class));

        verify(eventMapper, times(4)).insertOnce(any());
        verify(eventMapper, times(1)).findByRunIdAndDedupeKey(
                runId, "form-create:" + runId + ":" + EVENT_FALLBACK);
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly(EVENT_FALLBACK, EVENT_EVALUATE_FAILED);
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_FALLBACK,
                        "form-create:" + runId + ":" + EVENT_EVALUATE_FAILED);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactlyInAnyOrder("RUN_RECEIVED", "RUN_ENQUEUE_FAILED",
                        EVENT_FALLBACK, EVENT_EVALUATE_FAILED);
    }

    @Test
    void createRun_step7PrepareFailure_mergesIntoUnifiedFailureAppendsPreparationEventAfterCloseAndReportsOnce() {
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            return pendingOutcome(runId, EVENT_FALLBACK);
        });
        ModelSendBlockedException preparationFailure = new ModelSendBlockedException(
                ModelSendBlocked.PROMPT_SOURCE_MISSING, "提示词集合缺失");
        when(preparation.ensurePrepared(anyString())).thenThrow(preparationFailure);

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(preparationFailure);
        verify(runMapper, times(1)).markUnacceptedCreateFailed(
                runId, USER, ModelSendBlocked.PROMPT_SOURCE_MISSING);
        verify(runMapper, never()).markFormCreateAccepted(anyString(), anyString());
        verify(preparation, times(1)).ensurePrepared(runId);
        verify(reporter, times(1)).reportRootSync(runId);
        verify(reporter, never()).reportRootSync(anyString(), any(FreezeOutcome.class));

        InOrder closeThenEvent = inOrder(runMapper, eventMapper);
        closeThenEvent.verify(runMapper).markUnacceptedCreateFailed(
                runId, USER, ModelSendBlocked.PROMPT_SOURCE_MISSING);
        closeThenEvent.verify(eventMapper).insertOnce(argThat((AgentRunEvent event) ->
                EVENT_PREPARATION_FAILED.equals(event.getEventType())));

        AgentRunEvent preparationEvent = eventsByDedupeKey.get(
                dedupeMapKey(runId, "form-create:" + runId + ":" + EVENT_PREPARATION_FAILED));
        assertThat(preparationEvent).isNotNull();
        assertThat(preparationEvent.getPayloadJson())
                .contains("\"model_send_blocked\":true")
                .contains("\"model_send_block_code\":\"PROMPT_SOURCE_MISSING\"");
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly(EVENT_FALLBACK, EVENT_PREPARATION_FAILED);
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_FALLBACK,
                        "form-create:" + runId + ":" + EVENT_PREPARATION_FAILED);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactlyInAnyOrder("RUN_RECEIVED", "RUN_ENQUEUE_FAILED",
                        EVENT_FALLBACK, EVENT_PREPARATION_FAILED);
    }

    @Test
    void createRun_step7PrepareFailureWhenCloseReturnsFalse_stillAppendsPreparationFailedEvent() {
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            return pendingOutcome(runId, EVENT_FALLBACK);
        });
        when(runMapper.markUnacceptedCreateFailed(anyString(), anyString(), anyString())).thenReturn(0);
        ModelSendBlockedException preparationFailure = new ModelSendBlockedException(
                ModelSendBlocked.PROMPT_SOURCE_MISSING, "提示词集合缺失");
        when(preparation.ensurePrepared(anyString())).thenThrow(preparationFailure);

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(preparationFailure);
        verify(runMapper, times(1)).markUnacceptedCreateFailed(
                runId, USER, ModelSendBlocked.PROMPT_SOURCE_MISSING);
        verify(reporter, times(1)).reportRootSync(runId);

        AgentRunEvent preparationEvent = eventsByDedupeKey.get(
                dedupeMapKey(runId, "form-create:" + runId + ":" + EVENT_PREPARATION_FAILED));
        assertThat(preparationEvent).isNotNull();
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactlyInAnyOrder("RUN_RECEIVED", EVENT_FALLBACK, EVENT_PREPARATION_FAILED);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .doesNotContain("RUN_ENQUEUE_FAILED");
    }

    @Test
    void createRun_step7NonBlockingFailure_UsesFixedPromptUnreadableCloseReasonWithoutPreparationEvent() {
        IllegalStateException preparationFailure = new IllegalStateException("提示词选择读取失败");
        when(preparation.ensurePrepared(anyString())).thenThrow(preparationFailure);

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(preparationFailure);
        verify(runMapper, times(1)).markUnacceptedCreateFailed(runId, USER, "PROMPT_UNREADABLE");
        verify(runMapper, never()).markFormCreateAccepted(anyString(), anyString());
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactlyInAnyOrder("RUN_RECEIVED", "RUN_ENQUEUE_FAILED");
        AgentRunEvent closeEvent = allPersistedEvents.stream()
                .filter(event -> "RUN_ENQUEUE_FAILED".equals(event.getEventType()))
                .findFirst()
                .orElseThrow();
        assertThat(closeEvent.getPayloadJson()).contains("\"reason\":\"PROMPT_UNREADABLE\"");
    }

    @Test
    void createRun_step8AcceptMarkerZeroRows_isTreatedAsFailureClosesOnceReportsOnceAndPropagatesFailure() {
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            return pendingOutcome(runId, EVENT_FALLBACK);
        });
        when(runMapper.markFormCreateAccepted(anyString(), anyString())).thenReturn(0);

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        String expectedReason = "运行受理标记未能写入，创建未完成: runId=" + runId;
        assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage(expectedReason);
        verify(runMapper, times(1)).markFormCreateAccepted(runId, USER);
        verify(runMapper, times(1)).markUnacceptedCreateFailed(runId, USER, expectedReason);
        verify(preparation, times(1)).ensurePrepared(runId);
        verify(reporter, times(1)).reportRootSync(runId);
        verify(reporter, never()).reportRootSync(anyString(), any(FreezeOutcome.class));
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_FALLBACK);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactlyInAnyOrder("RUN_RECEIVED", EVENT_FALLBACK, "RUN_ENQUEUE_FAILED");
    }

    @Test
    void createRun_closeThrows_stillAppendsPendingEventsAndReportsWithCloseFailureSuppressed() {
        AtomicReference<FreezeOutcome> frozen = new AtomicReference<>();
        when(coordinator.freezeForm(anyString(), anyString())).thenAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            FreezeOutcome outcome = reportableOutcome(runId, List.of(
                    PendingRunEvent.of(runId, EVENT_EVALUATE_FAILED, Map.of("run_id", runId))));
            frozen.set(outcome);
            return outcome;
        });
        RuntimeException confirmFailure = new IllegalStateException("步骤5写库异常");
        when(coordinator.confirmFormExperiment(
                anyString(), anyString(), anyString(), any(FreezeOutcome.class)))
                .thenThrow(confirmFailure);
        RuntimeException closeFailure = new IllegalStateException("关闭未受理运行异常");
        when(runMapper.markUnacceptedCreateFailed(anyString(), anyString(), anyString()))
                .thenThrow(closeFailure);

        Throwable thrown = catchThrowable(() -> createRun());

        String runId = storedRun.getId();
        assertThat(thrown).isSameAs(confirmFailure);
        assertThat(thrown.getSuppressed()).contains(closeFailure);
        verify(runMapper, times(1)).markUnacceptedCreateFailed(runId, USER, "步骤5写库异常");
        verify(runMapper, never()).markFormCreateAccepted(anyString(), anyString());
        verify(reporter, times(1)).reportRootSync(eq(runId), same(frozen.get()));
        verify(reporter, never()).reportRootSync(anyString());
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly(EVENT_EVALUATE_FAILED);
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_EVALUATE_FAILED);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly("RUN_RECEIVED", EVENT_EVALUATE_FAILED);
    }

    @Test
    void repeatedCleanupFailedCreate_doesNotDuplicatePendingEventsBecauseAppendOnceUsesFixedDedupeKey() {
        String runId = "r-form-create-retry";
        storedRun = run(runId, USER);
        storedRun.setExt("{}");
        when(runMapper.markUnacceptedCreateFailed(eq(runId), eq(USER), anyString())).thenReturn(0);
        FreezeOutcome outcome = pendingOutcome(runId, EVENT_FALLBACK, EVENT_EVALUATE_FAILED);
        RuntimeException failure = new IllegalStateException("创建失败重试");

        ReflectionTestUtils.invokeMethod(service, "cleanupFailedCreate",
                runId, USER, failure, outcome, (RuntimeException) null);
        ReflectionTestUtils.invokeMethod(service, "cleanupFailedCreate",
                runId, USER, failure, outcome, (RuntimeException) null);

        verify(runMapper, times(2)).markUnacceptedCreateFailed(runId, USER, "创建失败重试");
        verify(eventMapper, times(4)).insertOnce(any());
        verify(eventMapper, times(1)).findByRunIdAndDedupeKey(
                runId, "form-create:" + runId + ":" + EVENT_FALLBACK);
        verify(eventMapper, times(1)).findByRunIdAndDedupeKey(
                runId, "form-create:" + runId + ":" + EVENT_EVALUATE_FAILED);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getEventType)
                .containsExactly(EVENT_FALLBACK, EVENT_EVALUATE_FAILED);
        assertThat(onceInsertedEvents).extracting(AgentRunEvent::getDedupeKey)
                .containsExactly("form-create:" + runId + ":" + EVENT_FALLBACK,
                        "form-create:" + runId + ":" + EVENT_EVALUATE_FAILED);
        assertThat(allPersistedEvents).extracting(AgentRunEvent::getDedupeKey)
                .doesNotHaveDuplicates();
    }

    // ------------------------------------------------------------------
    // 测试替身与辅助方法
    // ------------------------------------------------------------------

    private void stubEventInfrastructure() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(valueOperations.increment(anyString()))
                .thenAnswer(invocation -> (long) eventSeq.incrementAndGet());

        lenient().doAnswer(invocation -> {
            AgentRunEvent event = invocation.getArgument(0);
            recordPersisted(event);
            return 1;
        }).when(eventMapper).insert(any());

        lenient().doAnswer(invocation -> {
            AgentRunEvent event = invocation.getArgument(0);
            return insertOnceInMemory(event);
        }).when(eventMapper).insertOnce(any());

        lenient().when(eventMapper.findByRunIdAndSeq(anyString(), anyInt()))
                .thenAnswer(invocation -> {
                    String runId = invocation.getArgument(0);
                    int seq = invocation.getArgument(1);
                    return eventsBySeq.get(runId + ":" + seq);
                });

        lenient().when(eventMapper.findByRunIdAndDedupeKey(anyString(), anyString()))
                .thenAnswer(invocation -> {
                    String runId = invocation.getArgument(0);
                    String dedupeKey = invocation.getArgument(1);
                    return eventsByDedupeKey.get(dedupeMapKey(runId, dedupeKey));
                });
    }

    private void stubRunAndLeaseInfrastructure() {
        lenient().when(leaseStore.find(anyString()))
                .thenAnswer(invocation -> Optional.of(ownedLease(invocation.getArgument(0), INSTANCE_OWNER)));

        lenient().doAnswer(invocation -> {
            AgentRun run = invocation.getArgument(0);
            storedRun = run;
            return 1;
        }).when(runMapper).insert(any());

        lenient().when(runMapper.findByIdAndUser(anyString(), anyString()))
                .thenAnswer(invocation -> {
                    String runId = invocation.getArgument(0);
                    String userId = invocation.getArgument(1);
                    if (storedRun != null
                            && Objects.equals(storedRun.getId(), runId)
                            && Objects.equals(storedRun.getUserId(), userId)) {
                        return storedRun;
                    }
                    return null;
                });

        lenient().when(runMapper.findByIdAndUserForDeployment(
                        anyString(), anyString(), anyString(), nullable(String.class)))
                .thenAnswer(invocation -> storedRun);
    }

    private int insertOnceInMemory(AgentRunEvent event) {
        String key = dedupeMapKey(event.getRunId(), event.getDedupeKey());
        if (eventsByDedupeKey.containsKey(key)) {
            return 0;
        }
        eventsByDedupeKey.put(key, event);
        onceInsertedEvents.add(event);
        recordPersisted(event);
        return 1;
    }

    private void recordPersisted(AgentRunEvent event) {
        allPersistedEvents.add(event);
        if (event.getRunId() != null && event.getSeq() != null) {
            eventsBySeq.put(event.getRunId() + ":" + event.getSeq(), event);
        }
    }

    private void writeFormExperimentIntoStoredRun(FreezeOutcome outcome) {
        if (storedRun == null || outcome == null || outcome.formExperiment() == null) {
            return;
        }
        try {
            ObjectNode ext = (ObjectNode) objectMapper.readTree(storedRun.getExt());
            ext.set("form_experiment", objectMapper.valueToTree(outcome.formExperiment().toMap()));
            storedRun.setExt(objectMapper.writeValueAsString(ext));
        } catch (Exception failure) {
            throw new IllegalStateException("无法把冻结记录写入测试内存 ext", failure);
        }
    }

    private AgentRunEventService.RunCreation createRun() {
        return service.createRun(USER, "hello", "{}", null, "m", "e", false, "openrouter", 2,
                false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);
    }

    private static String dedupeMapKey(String runId, String dedupeKey) {
        return runId + "|" + dedupeKey;
    }

    /** 旧形态冻结结果 + 指定待追加事件；每个事件按固定规则生成去重键。 */
    private static FreezeOutcome pendingOutcome(String runId, String... eventTypes) {
        FormExperimentRecord record = new FormExperimentRecord();
        record.sourceKind = FormExperimentRecord.SOURCE_HOT_DEFAULT;
        record.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
        record.skippedReason = FormExperimentCoordinator.SKIPPED_NO_EXPERIMENT;
        List<PendingRunEvent> pending = new ArrayList<>();
        for (String eventType : eventTypes) {
            pending.add(PendingRunEvent.of(runId, eventType,
                    Map.of("run_id", runId, "event_type", eventType)));
        }
        return new FreezeOutcome(record, null, null, null, pending);
    }

    /** 可上报的冻结结果（有实验编号与分配编号），可附带待追加事件。 */
    private static FreezeOutcome reportableOutcome(String runId, List<PendingRunEvent> pendingEvents) {
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = "exp-arch-1";
        record.assignmentId = "assign-1";
        record.candidateId = "cand-1";
        record.configurationVersion = 2L;
        record.sourceKind = FormExperimentRecord.SOURCE_EXPERIMENT;
        record.valueJson = FormArchitecture.legacy().toJson();
        record.applied = FormArchitecture.legacy();
        record.appliedJson = FormArchitecture.legacy().toJson();
        record.toolProfileId = FormArchitecture.legacy().toolProfileId();
        record.usageStatus = FormExperimentRecord.USAGE_PENDING;
        record.usageAttemptId = "attempt-" + runId;
        record.usageCallId = "call-" + runId;
        return new FreezeOutcome(record, null, null, null, pendingEvents);
    }
}
