package world.willfrog.alphafrogmicro.frontend.controller.agent;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentModelsRequest;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentModelListResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentModelResponse;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentAuthSupport;

import java.util.ArrayList;
import java.util.List;

@RestController
@Slf4j
public class AgentConfigController {

    @DubboReference(group = "langchain", check = false)
    private AgentDubboService agentDubboServiceLangchain;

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
        List<SearchSourceResponse> items = new ArrayList<>();
        for (SearchSourceResponse item : List.of(
                new SearchSourceResponse("ah_market", "AH市场", "A股及港股相关资讯"),
                new SearchSourceResponse("us_market", "美国市场", "美股及美股中概相关资讯"),
                new SearchSourceResponse("apac_market", "亚太市场", "日韩东南亚等市场资讯"),
                new SearchSourceResponse("eu_market", "欧洲市场", "欧洲主要市场资讯"),
                new SearchSourceResponse("emerging_market", "其他新兴市场", "拉美、中东、非洲等市场")
        )) {
            if (searchSourceAllowed(capabilities, item.id())) {
                items.add(item);
            }
        }
        return ResponseWrapper.success(items);
    }

    private ResponseWrapper<List<RetrievalSourceResponse>> retrievalSourcesInternal(Authentication authentication) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        if (!caller.authenticated()) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        UserCapabilities capabilities = userCapabilityResolver.resolve(caller.user());
        List<RetrievalSourceResponse> items = new ArrayList<>();
        for (RetrievalSourceResponse item : List.of(
                new RetrievalSourceResponse("news", "新闻资讯", 2),
                new RetrievalSourceResponse("announcement", "公告信息", 5),
                new RetrievalSourceResponse("report", "券商研报", 10)
        )) {
            if (retrievalSourceAllowed(capabilities, item.id())) {
                items.add(item);
            }
        }
        return ResponseWrapper.success(items);
    }

    private static boolean searchSourceAllowed(UserCapabilities capabilities, String id) {
        List<String> allowed = capabilities.allowedSearchSources();
        if (allowed == null || allowed.isEmpty()) {
            return false;
        }
        return allowed.contains(id) || allowed.contains("external_info");
    }

    private static boolean retrievalSourceAllowed(UserCapabilities capabilities, String id) {
        List<String> allowed = capabilities.allowedRetrievalSources();
        if (allowed == null || allowed.isEmpty()) {
            return false;
        }
        if (allowed.contains(id)) {
            return true;
        }
        return "report".equals(id) && allowed.contains("research_report");
    }

    private record SearchSourceResponse(String id, String name, String desc) {
    }

    private record RetrievalSourceResponse(String id, String name, Integer cost) {
    }
}
