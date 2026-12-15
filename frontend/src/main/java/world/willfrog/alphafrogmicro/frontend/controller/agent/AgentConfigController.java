package world.willfrog.alphafrogmicro.frontend.controller.agent;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentModelsRequest;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentModelListResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentModelResponse;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentAuthSupport;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Agent 配置目录接口。
 *
 * <p>搜索来源与知识库来源均从外部资讯服务的实时渠道目录读取，再按当前账号的业务角色权限过滤。
 * 远程目录不可用时按账号有权来源降级返回，并统一标记为不可用。</p>
 */
@RestController
@Slf4j
public class AgentConfigController {

    private static final String FAMILY_WEB_SEARCH = "WEB_SEARCH";
    private static final String FAMILY_KNOWLEDGE_BASE = "KNOWLEDGE_BASE";
    private static final String SCOPE_BACKEND_CHANNEL = "backend_channel";
    private static final String EXTERNAL_INFO_ID = "external_info";
    private static final String ANNOUNCEMENT_ID = "announcement";
    private static final String RESEARCH_REPORT_ID = "research_report";

    @DubboReference(group = "langchain", check = false)
    private AgentDubboService agentDubboServiceLangchain;

    @Autowired
    @Qualifier("marketNewsExternalInfoService")
    private ExternalInfoDubboService externalInfoDubboService;

    private final AgentAuthSupport authSupport;
    private final UserCapabilityResolver userCapabilityResolver;

    public AgentConfigController(AgentAuthSupport authSupport, UserCapabilityResolver userCapabilityResolver) {
        this.authSupport = authSupport;
        this.userCapabilityResolver = userCapabilityResolver;
    }

    private AgentDubboService resolveService() {
        return agentDubboServiceLangchain;
    }

    @GetMapping("/api/agent/models")
    public ResponseWrapper<AgentModelListResponse> models(Authentication authentication) {
        return listModels(authentication);
    }

    @GetMapping("/api/agent/config/search-sources")
    public ResponseWrapper<List<SearchSourceResponse>> searchSources(Authentication authentication) {
        return searchSourcesInternal(authentication);
    }

    @GetMapping("/api/agent/config/retrieval-sources")
    public ResponseWrapper<List<RetrievalSourceResponse>> retrievalSources(Authentication authentication) {
        return retrievalSourcesInternal(authentication);
    }

    private ResponseWrapper<AgentModelListResponse> listModels(Authentication authentication) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        if (!caller.authenticated()) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            var resp = resolveService().listModels(
                    ListAgentModelsRequest.newBuilder().setUserId(caller.userId()).build()
            );
            UserCapabilities capabilities = userCapabilityResolver.resolve(caller.user());
            List<AgentModelResponse> models = new ArrayList<>();
            for (var model : resp.getModelsList()) {
                if (!capabilities.allowsModelFeatures(model.getFeaturesList())) {
                    continue;
                }
                List<String> validProviders = capabilities.allowCustomProvider()
                        ? model.getValidProvidersList()
                        : List.of();
                models.add(new AgentModelResponse(
                        model.getId(),
                        model.getDisplayName(),
                        model.getEndpoint(),
                        model.getCompositeId(),
                        model.getBaseRate(),
                        model.getFeaturesList(),
                        validProviders
                ));
            }
            return ResponseWrapper.success(new AgentModelListResponse(models));
        } catch (RpcException e) {
            log.error("查询模型列表失败: {}", e.getMessage());
            return ResponseWrapper.error(ResponseCode.EXTERNAL_SERVICE_ERROR, "查询模型列表失败");
        } catch (Exception e) {
            log.error("查询模型列表失败", e);
            return ResponseWrapper.error(ResponseCode.SYSTEM_ERROR, "查询模型列表失败");
        }
    }

    private ResponseWrapper<List<SearchSourceResponse>> searchSourcesInternal(Authentication authentication) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        if (!caller.authenticated()) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        UserCapabilities capabilities = userCapabilityResolver.resolve(caller.user());
        Set<String> allowed = toOrderedSet(capabilities == null ? null : capabilities.allowedSearchSources());
        ListExternalChannelsResponse response = fetchChannels(FAMILY_WEB_SEARCH);
        if (response == null) {
            // 远程目录不可用时按账号有权来源降级，全部标记为暂不可用
            return ResponseWrapper.success(degradeSearchSources(allowed));
        }
        List<SearchSourceResponse> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (DynamicChannelDescriptor channel : response.getChannelsList()) {
            String id = channel.getChannelId();
            if (id == null || id.isBlank() || !allowed.contains(id) || !seen.add(id)) {
                continue;
            }
            SearchSourceMeta meta = searchSourceMeta(id);
            items.add(new SearchSourceResponse(
                    id,
                    firstNonBlank(channel.getName(), meta.name()),
                    firstNonBlank(channel.getDesc(), meta.desc()),
                    channel.getAvailable(),
                    firstNonBlank(channel.getCreditHint(), meta.creditHint()),
                    firstNonBlank(channel.getScopeType(), meta.scopeType())
            ));
        }
        return ResponseWrapper.success(items);
    }

    private ResponseWrapper<List<RetrievalSourceResponse>> retrievalSourcesInternal(Authentication authentication) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        if (!caller.authenticated()) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        // 知识库未对账号开放时直接返回空数组，不依赖远程目录
        if (!userCapabilityResolver.isRagOpenFor(caller.user())) {
            return ResponseWrapper.success(List.of());
        }
        UserCapabilities capabilities = userCapabilityResolver.resolve(caller.user());
        Set<String> allowed = toOrderedSet(capabilities == null ? null : capabilities.allowedRetrievalSources());
        ListExternalChannelsResponse response = fetchChannels(FAMILY_KNOWLEDGE_BASE);
        if (response == null) {
            // 远程目录不可用时按账号有权来源降级，全部标记为暂不可用
            return ResponseWrapper.success(degradeRetrievalSources(allowed));
        }
        List<RetrievalSourceResponse> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (DynamicChannelDescriptor channel : response.getChannelsList()) {
            String id = channel.getChannelId();
            if (id == null || id.isBlank() || !allowed.contains(id) || !seen.add(id)) {
                continue;
            }
            RetrievalSourceMeta meta = retrievalSourceMeta(id);
            List<String> docTypes = channel.getDocTypesList().isEmpty()
                    ? meta.docTypes()
                    : List.copyOf(channel.getDocTypesList());
            int cost = channel.getCost() > 0 ? channel.getCost() : meta.cost();
            items.add(new RetrievalSourceResponse(
                    id,
                    firstNonBlank(channel.getName(), meta.name()),
                    firstNonBlank(channel.getDesc(), meta.desc()),
                    channel.getAvailable(),
                    cost,
                    docTypes
            ));
        }
        return ResponseWrapper.success(items);
    }

    /** 查询外部资讯服务的渠道目录；调用失败时返回 null，由调用方执行降级。 */
    private ListExternalChannelsResponse fetchChannels(String channelFamily) {
        ExternalInfoDubboService service = externalInfoDubboService;
        if (service == null) {
            log.error("外部资讯渠道目录服务未注入，按账号有权来源降级返回: family={}", channelFamily);
            return null;
        }
        try {
            return service.listExternalChannels(
                    ListExternalChannelsRequest.newBuilder()
                            .setChannelFamily(channelFamily)
                            .build());
        } catch (RpcException e) {
            log.error("查询外部资讯渠道目录失败，按账号有权来源降级返回: family={}, error={}",
                    channelFamily, e.getMessage());
            return null;
        } catch (Exception e) {
            log.error("查询外部资讯渠道目录失败，按账号有权来源降级返回: family={}", channelFamily, e);
            return null;
        }
    }

    private List<SearchSourceResponse> degradeSearchSources(Set<String> allowed) {
        List<SearchSourceResponse> items = new ArrayList<>();
        for (String id : allowed) {
            SearchSourceMeta meta = searchSourceMeta(id);
            items.add(new SearchSourceResponse(
                    id, meta.name(), meta.desc(), false, meta.creditHint(), meta.scopeType()));
        }
        return items;
    }

    private List<RetrievalSourceResponse> degradeRetrievalSources(Set<String> allowed) {
        List<RetrievalSourceResponse> items = new ArrayList<>();
        for (String id : allowed) {
            RetrievalSourceMeta meta = retrievalSourceMeta(id);
            items.add(new RetrievalSourceResponse(
                    id, meta.name(), meta.desc(), false, meta.cost(), meta.docTypes()));
        }
        return items;
    }

    private static Set<String> toOrderedSet(List<String> values) {
        Set<String> result = new LinkedHashSet<>();
        if (values == null) {
            return result;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                result.add(value.trim());
            }
        }
        return result;
    }

    private static SearchSourceMeta searchSourceMeta(String id) {
        if (EXTERNAL_INFO_ID.equals(id)) {
            return new SearchSourceMeta(
                    "外部资讯搜索",
                    "通过外部资讯服务检索公开网页资讯",
                    "",
                    SCOPE_BACKEND_CHANNEL);
        }
        return new SearchSourceMeta(id, "", "", SCOPE_BACKEND_CHANNEL);
    }

    private static RetrievalSourceMeta retrievalSourceMeta(String id) {
        if (ANNOUNCEMENT_ID.equals(id)) {
            return new RetrievalSourceMeta(
                    "上市公司公告",
                    "沪深港公告原文",
                    5,
                    List.of(ANNOUNCEMENT_ID));
        }
        if (RESEARCH_REPORT_ID.equals(id)) {
            return new RetrievalSourceMeta(
                    "券商研究报告",
                    "行业与公司研报",
                    10,
                    List.of(RESEARCH_REPORT_ID));
        }
        return new RetrievalSourceMeta(id, "", 0, List.of(id));
    }

    private static String firstNonBlank(String value, String fallback) {
        return value != null && !value.isBlank() ? value : fallback;
    }

    private record SearchSourceMeta(String name, String desc, String creditHint, String scopeType) {
    }

    private record RetrievalSourceMeta(String name, String desc, int cost, List<String> docTypes) {
    }

    private record SearchSourceResponse(
            String id,
            String name,
            String desc,
            boolean available,
            String creditHint,
            String scopeType
    ) {
    }

    private record RetrievalSourceResponse(
            String id,
            String name,
            String desc,
            boolean available,
            int cost,
            List<String> docTypes
    ) {
    }
}
