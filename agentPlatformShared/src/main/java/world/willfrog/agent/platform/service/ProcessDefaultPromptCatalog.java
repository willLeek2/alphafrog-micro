package world.willfrog.agent.platform.service;

import jakarta.annotation.PostConstruct;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.prompt.PromptSelectionCoordinator;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.alphafrogmicro.common.racing.RacingClientSettings;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptClient;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptClientConfiguration;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptSetReader;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.common.racing.error.RacingFailure;
import world.willfrog.racing.idl.GetPromptSetDefaultRequest;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSetDefault;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.TargetIdentity;

/**
 * 没有根运行时读取环境默认集合，供对外工具目录和覆盖基线使用。
 *
 * <p>每 10 秒刷新一次。读到的成员写入 {@link PromptAuthority} 作为进程基线；
 * 若本进程已成功加载过泳道覆盖，目录里的工具说明取覆盖叠加后的生效正文。</p>
 */
@Component
@Import(RacingPromptClientConfiguration.class)
@Slf4j
public class ProcessDefaultPromptCatalog {
    private static final AtomicReference<ProcessDefaultPromptCatalog> INSTANCE = new AtomicReference<>();

    private final RacingPromptClient prompts;
    private final RacingPromptSetReader setReader;
    private final RacingClientSettings settings;
    private final PromptOverlayLoader overlayLoader;
    private final Object reloadLock = new Object();
    private volatile boolean loaded;
    private volatile PromptSetVersionRef loadedVersion;

    @Autowired
    public ProcessDefaultPromptCatalog(RacingPromptClient prompts, RacingPromptSetReader setReader,
                                       RacingClientSettings settings,
                                       @Autowired(required = false) PromptOverlayLoader overlayLoader) {
        this.prompts = Objects.requireNonNull(prompts);
        this.setReader = Objects.requireNonNull(setReader);
        this.settings = Objects.requireNonNull(settings);
        this.overlayLoader = overlayLoader;
        INSTANCE.set(this);
    }

    @PostConstruct
    public void load() {
        refreshQuietly();
    }

    @Scheduled(fixedDelayString = "${agent.llm.prompt-overlay-refresh-interval-ms:10000}")
    public void refresh() {
        refreshQuietly();
    }

    static void ensureBaseLoaded() {
        if (PromptAuthority.shared().hasLoadedBase()) {
            return;
        }
        ProcessDefaultPromptCatalog catalog = INSTANCE.get();
        if (catalog != null) {
            catalog.refreshQuietly();
        }
        if (PromptAuthority.shared().hasLoadedBase()) {
            return;
        }
        try {
            PromptAuthority.shared().ensureBaseFromLoader();
        } catch (RuntimeException ignored) {
            // 生产环境程序包没有 143 份正文，这里失败后改报 PROMPT_SOURCE_MISSING。
        }
        if (!PromptAuthority.shared().hasLoadedBase()) {
            throw missing("环境默认集合尚未读取，工具说明不可用");
        }
    }

    private void refreshQuietly() {
        try {
            refreshNow();
        } catch (RuntimeException failure) {
            ModelSendBlocks.find(failure).ifPresentOrElse(
                    blocked -> log.error("Process default prompt catalog refresh failed: {}", blocked.code()),
                    () -> log.error("Process default prompt catalog refresh failed", failure));
        }
    }

    void refreshNow() {
        synchronized (reloadLock) {
            try {
                TargetIdentity target = settings.target();
                PromptScope scope = PromptScope.newBuilder()
                        .setEnvironment(target.getEnvironment())
                        .setScopeInstanceId(target.getTargetScopeInstanceId())
                        .build();
                RuntimeCallContext context = RuntimeCallContext.newBuilder()
                        .setTarget(target)
                        .setCurrentRunId("process-default-catalog")
                        .setOperationId("process-default-catalog")
                        .setCallerGenerationId(settings.callerGenerationId())
                        .build();
                PromptSetDefault defaults = prompts.getSetDefault(GetPromptSetDefaultRequest.newBuilder()
                        .setContext(context)
                        .setScope(scope)
                        .setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME)
                        .build());
                Map<String, String> bodies = setReader.readMemberBodies(context, defaults.getVersion());
                PromptAuthority.shared().replaceBaseFromMembers(bodies);
                loadedVersion = defaults.getVersion();
                loaded = true;
                if (overlayLoader != null && overlayLoader.current().applied()) {
                    log.debug("Process default prompt catalog refreshed under applied overlay: set={} version={}",
                            defaults.getVersion().getPromptSetId(), defaults.getVersion().getVersion());
                }
            } catch (RuntimeException failure) {
                ModelSendBlocked marker = ModelSendBlocks.find(failure).orElse(null);
                if (marker != null) {
                    throw missing(marker.reason(), marker.racingFailure());
                }
                if (failure instanceof RacingCallException racing) {
                    throw missing("环境默认集合读取未确认", RacingFailure.from(racing.error()));
                }
                if (failure instanceof PromptConfigurationException) {
                    throw missing(failure.getMessage());
                }
                throw missing("环境默认集合读取未确认");
            }
        }
    }

    static void detachForTesting() {
        INSTANCE.set(null);
    }

    boolean loaded() {
        return loaded;
    }

    PromptSetVersionRef loadedVersion() {
        return loadedVersion;
    }

    private static ModelSendBlockedException missing(String reason) {
        return new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, reason);
    }

    private static ModelSendBlockedException missing(String reason, RacingFailure failure) {
        return new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, reason, failure);
    }
}
