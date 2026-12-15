package world.willfrog.externalinfo.channel;

import com.google.protobuf.ByteString;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.externalinfo.config.WebSearchChannelSettings;
import world.willfrog.externalinfo.search.SearchLlmConfigResolver;
import world.willfrog.externalinfo.search.WebSearchOrchestrator;

import java.util.List;

/**
 * 网页搜索渠道提供者：对外暴露 external_info 渠道，并把统一查询转给网页搜索编排器。
 *
 * <p>是否可用取决于两件事：允许清单里包含 external_info，且至少一个搜索后端同时配置了
 * baseUrl 与 apiKey。每次发现渠道都重新读取当前生效配置，支持热配置更新。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SearchChannelProvider implements InformationChannelProvider {

    public static final String CHANNEL_ID = "external_info";
    public static final String PERMISSION_KEY = "allowedSearchSources";

    private static final List<String> SEARCH_BACKENDS = List.of("exa", "perplexity", "tavily");
    private static final String CREDIT_HINT_AVAILABLE = "按所选搜索后端单次计费";
    private static final String CREDIT_HINT_UNAVAILABLE = "未配置可用的搜索后端";

    private final WebSearchChannelSettings channelSettings;
    private final SearchLlmConfigResolver configResolver;
    private final WebSearchOrchestrator webSearchOrchestrator;

    @Override
    public ChannelFamily family() {
        return ChannelFamily.WEB_SEARCH;
    }

    @Override
    public boolean isEnabledByConfig() {
        try {
            return channelSettings != null && channelSettings.isProviderAllowed(CHANNEL_ID);
        } catch (Exception e) {
            log.warn("读取网页搜索渠道允许清单失败，按未启用处理: error={}", e.getMessage());
            return false;
        }
    }

    @Override
    public List<DynamicChannelDescriptor> discoverChannels() {
        try {
            boolean allowed = isEnabledByConfig();
            boolean backendConfigured = hasConfiguredBackend();
            boolean available = allowed && backendConfigured;
            // 积分提示按当前可用后端给出，未配置任何搜索后端时明确说明
            String creditHint = backendConfigured ? CREDIT_HINT_AVAILABLE : CREDIT_HINT_UNAVAILABLE;
            return List.of(new DynamicChannelDescriptor(
                    CHANNEL_ID,
                    ChannelFamily.WEB_SEARCH,
                    ChannelScopeType.BACKEND_CHANNEL,
                    "外部资讯搜索",
                    "通过外部资讯服务检索公开网页资讯",
                    available,
                    creditHint,
                    PERMISSION_KEY,
                    0,
                    List.of()
            ));
        } catch (Exception e) {
            log.warn("探测网页搜索渠道失败，降级为不可用: error={}", e.getMessage());
            return List.of(new DynamicChannelDescriptor(
                    CHANNEL_ID,
                    ChannelFamily.WEB_SEARCH,
                    ChannelScopeType.BACKEND_CHANNEL,
                    "外部资讯搜索",
                    "通过外部资讯服务检索公开网页资讯",
                    false,
                    CREDIT_HINT_UNAVAILABLE,
                    PERMISSION_KEY,
                    0,
                    List.of()
            ));
        }
    }

    @Override
    public ChannelQueryResult execute(ChannelQueryRequest request) {
        if (request == null) {
            return ChannelQueryResult.failure("INVALID_REQUEST", "网页搜索渠道查询请求为空");
        }
        if (!CHANNEL_ID.equals(request.channelId())) {
            return ChannelQueryResult.failure("SOURCE_NOT_ALLOWED",
                    "当前渠道标识不是 external_info: " + request.channelId());
        }
        if (!allowsExternalInfo(request.allowedSources())) {
            return ChannelQueryResult.failure("SOURCE_NOT_ALLOWED",
                    "allowed_sources 未包含 external_info，拒绝执行网页搜索");
        }
        if (!isEnabledByConfig()) {
            return ChannelQueryResult.failure("CHANNEL_DISABLED",
                    "网页搜索渠道未启用或不在允许清单中: " + CHANNEL_ID);
        }
        try {
            WebSearchRequest.Builder builder = WebSearchRequest.newBuilder()
                    .setQuery(request.query())
                    .setScene(request.scene())
                    .setBackend(request.backend())
                    .setStrength(request.strength())
                    .setSkipHotCache(request.skipHotCache())
                    .setSkipRagPrefetch(request.skipRagPrefetch())
                    .setTimeRangeStart(request.timeRangeStart())
                    .setTimeRangeEnd(request.timeRangeEnd())
                    .setMaxResults(request.maxResults())
                    .setRunId(request.runId())
                    .setUserId(request.userId())
                    .setRuntimeCallContext(ByteString.copyFrom(request.runtimeCallContext()))
                    .setPromptSelection(ByteString.copyFrom(request.promptSelection()))
                    .addAllAllowedSources(request.allowedSources())
                    .addAllRagPrefetchDocTypes(request.ragPrefetchDocTypes());
            WebSearchResponse response = webSearchOrchestrator.search(builder.build());
            if (response == null) {
                return ChannelQueryResult.failure("WEB_SEARCH_FAILED", "网页搜索未返回结果");
            }
            if (!response.getOk()) {
                String errorCode = response.getErrorCode().isBlank()
                        ? "WEB_SEARCH_FAILED" : response.getErrorCode();
                String errorMessage = response.getErrorMessage().isBlank()
                        ? "网页搜索执行失败" : response.getErrorMessage();
                return ChannelQueryResult.failure(errorCode, errorMessage);
            }
            return ChannelQueryResult.success(response);
        } catch (Exception e) {
            log.warn("网页搜索渠道执行失败: error={}", e.getMessage());
            return ChannelQueryResult.failure("WEB_SEARCH_FAILED", "网页搜索执行失败: " + safeMessage(e));
        }
    }

    private boolean hasConfiguredBackend() {
        if (configResolver == null) {
            return false;
        }
        for (String backend : SEARCH_BACKENDS) {
            SearchLlmConfigResolver.ResolvedBackendConfig config = configResolver.resolveBackendConfig(backend);
            if (config != null && hasText(config.baseUrl()) && hasText(config.apiKey())) {
                return true;
            }
        }
        return false;
    }

    private boolean allowsExternalInfo(List<String> allowedSources) {
        if (allowedSources == null) {
            return false;
        }
        for (String source : allowedSources) {
            if (source != null && CHANNEL_ID.equals(source.trim())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
