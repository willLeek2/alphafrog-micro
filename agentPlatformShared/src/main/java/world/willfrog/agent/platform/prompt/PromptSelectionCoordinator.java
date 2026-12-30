package world.willfrog.agent.platform.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.backtest.BacktestSceneCapabilityComposer;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.experiment.ExperimentRunBindingStore;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.PromptOverlayLoader;
import world.willfrog.agent.platform.util.PromptFileLoader;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptClient;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptClientConfiguration;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.common.racing.error.RacingFailure;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSetDefaultChoice;
import world.willfrog.racing.idl.ResolvePromptSelectionRequest;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.TargetIdentity;

import static world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked.PROMPT_UNREADABLE;

/** 确认远端根选择后保存本地专属字段；兼容摘要需要补录完整定位。 */
@Component
@Import(RacingPromptClientConfiguration.class)
public final class PromptSelectionCoordinator {
    public static final String SELECTION_KEY = "agent.default_prompt_set";
    public static final String BUSINESS_NAME = "alphafrog.agent";
    public static final String REFERENCE_DATE_FIELD = "prompt_reference_date";
    public static final String EXPERIMENT_ID_FIELD = "prompt_set_experiment_id";
    private final RacingPromptClient prompts;
    private final ExperimentRunBindingStore bindings;
    private final AgentRunMapper runs;
    private final ObjectMapper json;
    private final PromptOverlayLoader overlayLoader;

    public PromptSelectionCoordinator(RacingPromptClient prompts, ExperimentRunBindingStore bindings,
                                       AgentRunMapper runs, ObjectMapper json, PromptOverlayLoader overlayLoader) {
        this.prompts = Objects.requireNonNull(prompts);
        this.bindings = Objects.requireNonNull(bindings);
        this.runs = Objects.requireNonNull(runs);
        this.json = Objects.requireNonNull(json);
        this.overlayLoader = Objects.requireNonNull(overlayLoader);
    }

    public PromptRunSelection ensurePrepared(RuntimeCallContext confirmedContext) {
        try {
            check(confirmedContext != null && confirmedContext.hasRoot() && confirmedContext.hasTarget(),
                    "提示词准备缺少已确认的根绑定");
            String rootId = confirmedContext.getRoot().getRootId();
            check(!rootId.isBlank(), "提示词准备缺少根编号");
            RuntimeCallContext savedBinding = bindings.saved(rootId);
            requireBinding(savedBinding, confirmedContext);
            RootPromptSettings settings = rootSettings(rootId);
            LocalDate referenceDate = settings.referenceDate();
            JsonNode saved = bindings.savedPromptSelection(rootId);
            if (saved != null) {
                check(saved.isObject() && saved.path("schema_version").isIntegralNumber()
                                && saved.path("schema_version").intValue() == PromptRunSelection.RACING_SCHEMA_VERSION,
                        "根运行保留旧摘要或未知选择结构，需要补录真实集合版本");
                PromptRunSelection local = PromptRunSelection.fromExt(saved);
                check(referenceDate.equals(local.referenceDate()), "根运行固定日期与已保存选择不一致");
                requireSelection(local.racingSelection(), confirmedContext, settings.businessName());
                return local;
            }
            TargetIdentity target = confirmedContext.getTarget();
            PromptSelection actual = prompts.resolveSelection(ResolvePromptSelectionRequest.newBuilder()
                    .setContext(confirmedContext).setSelectionKey(SELECTION_KEY)
                    .setExperimentId(settings.experimentId())
                    .setPromptSetDefault(PromptSetDefaultChoice.newBuilder().setBusinessName(settings.businessName())
                            .setScope(PromptScope.newBuilder().setEnvironment(target.getEnvironment())
                                    .setScopeInstanceId(target.getTargetScopeInstanceId())))
                    .build());
            requireSelection(actual, confirmedContext, settings.businessName());
            PromptRunSelection result = PromptRunSelection.fromRacing(actual, referenceDate);
            FrozenPromptOverlay freeze = overlayLoader.snapshotForRun(
                    target.getEnvironment(), target.getTargetScopeInstanceId());
            if (BacktestSceneCapabilityComposer.isBacktestRunExt(settings.ext())) {
                freeze = mergePortfolioRuleBacktestPrompts(freeze);
            }
            bindings.confirmFrozenPromptOverlay(confirmedContext, freeze.toExtMap());
            bindings.confirmPromptSelection(confirmedContext, result.toExtMap());
            return result;
        } catch (RuntimeException failure) {
            ModelSendBlocked marker = ModelSendBlocks.find(failure).orElse(null);
            if (marker != null) {
                throw new ModelSendBlockedException(marker.code(), marker.reason(), marker.racingFailure());
            }
            if (failure instanceof RacingCallException racing) {
                throw new ModelSendBlockedException(PROMPT_UNREADABLE,
                        "根运行提示词选择或本地保存尚未确认", RacingFailure.from(racing.error()));
            }
            throw blocked("根运行提示词选择或本地保存尚未确认");
        }
    }

    private RootPromptSettings rootSettings(String rootId) {
        try {
            AgentRun root = runs.findById(rootId);
            check(root != null && rootId.equals(root.getId()), "根运行记录不可读取");
            JsonNode ext = json.readTree(root.getExt());
            JsonNode date = ext == null ? null : ext.get(REFERENCE_DATE_FIELD);
            check(date != null && date.isTextual() && !date.textValue().isBlank(), "根运行缺少固定提示词日期");
            JsonNode experiment = ext.get(EXPERIMENT_ID_FIELD);
            check(experiment == null || experiment.isTextual(), "根运行的提示词实验编号无效");
            String experimentId = experiment == null ? "" : experiment.textValue();
            check(experimentId.isEmpty() || !experimentId.isBlank(), "根运行的提示词实验编号无效");
            // 业务场景标识取根运行锁定值：显式顶层 prompt_business_name → form_experiment.applied → 默认值。
            String businessName = world.willfrog.agent.platform.form.RootFormLock.promptBusinessName(ext);
            return new RootPromptSettings(LocalDate.parse(date.textValue()), experimentId, businessName, ext);
        } catch (ModelSendBlockedException failure) {
            throw failure;
        } catch (Exception failure) {
            throw blocked("根运行固定提示词日期或实验编号无法读取");
        }
    }

    private static void requireSelection(PromptSelection selection, RuntimeCallContext context, String businessName) {
        check(selection.hasRoot() && selection.getRoot().equals(context.getRoot()), "平台根选择归属不一致");
        check(selection.hasTarget() && sameLogicalTarget(selection.getTarget(), context.getTarget()),
                "平台根选择逻辑目标不一致");
        check(SELECTION_KEY.equals(selection.getSelectionKey()), "平台根选择键不一致");
        check(selection.hasSelectedTarget() && selection.getSelectedTarget().hasPromptSetVersion(),
                "根运行提示词准备只接受明确集合");
        check(selection.getSelectedTarget().getPromptSetVersion().getVersion() > 0, "根运行提示词准备缺少集合版本");
        check(selection.hasOrigin() && businessName.equals(selection.getOrigin().getBusinessName()),
                "平台根选择的业务默认来源不一致");
        check(selection.getOrigin().hasValueSource() || selection.getOrigin().hasExperiment(),
                "根选择缺少普通默认或实验来源");
        if (selection.getOrigin().hasExperiment()) {
            check(!selection.getOrigin().getExperiment().getExperimentId().isBlank(),
                    "平台根选择缺少已锁定实验编号");
        }
    }

    /**
     * 把规则分仓回测五条类路径片段合并进本次冻结覆盖，保留原 overlayRevision、valueSourceJson、
     * environment、scopeInstanceId。
     */
    static FrozenPromptOverlay mergePortfolioRuleBacktestPrompts(FrozenPromptOverlay freeze) {
        FrozenPromptOverlay source = freeze == null
                ? FrozenPromptOverlay.empty("", "")
                : freeze;
        Map<String, String> merged = new LinkedHashMap<>(source.prompts());
        for (String fragment : BacktestSceneCapabilityComposer.PROMPT_FRAGMENTS) {
            String text = PromptFileLoader.load(BacktestSceneCapabilityComposer.promptResourcePath(fragment));
            if (text != null && !text.isBlank()) {
                merged.put(fragment, text);
            }
        }
        return new FrozenPromptOverlay(
                source.overlayRevision(),
                source.valueSourceJson(),
                source.environment(),
                source.scopeInstanceId(),
                merged);
    }

    private record RootPromptSettings(
            LocalDate referenceDate, String experimentId, String businessName, JsonNode ext) { }

    private static void requireBinding(RuntimeCallContext saved, RuntimeCallContext confirmed) {
        check(saved != null && saved.hasRoot() && saved.hasTarget()
                        && saved.getRoot().equals(confirmed.getRoot())
                        && sameLogicalTarget(saved.getTarget(), confirmed.getTarget()),
                "提示词准备与持久根绑定不一致");
    }

    private static boolean sameLogicalTarget(TargetIdentity left, TargetIdentity right) {
        return left.getEnvironment().equals(right.getEnvironment())
                && left.getTargetScopeInstanceId().equals(right.getTargetScopeInstanceId())
                && left.getTargetRouteTag().equals(right.getTargetRouteTag());
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw blocked(reason);
    }

    private static ModelSendBlockedException blocked(String reason) {
        return new ModelSendBlockedException(PROMPT_UNREADABLE, reason);
    }
}
