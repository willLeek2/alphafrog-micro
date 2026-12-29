package world.willfrog.agentlangchain.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.service.tool.ToolProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agentlangchain.execution.RootTreeCallBudget;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.agentlangchain.tools.ToolRouterToolProvider;
import world.willfrog.agentlangchain.tools.ToolExecutorPromptPreparation;
import world.willfrog.agentlangchain.execution.PersistentSubAgentToolBridge;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;

/**
 * 把基于 {@link ToolRouter} 的 {@link ToolProvider} 注册给 AiServices 使用。
 */
@Configuration
@ConditionalOnBean({ToolRouter.class, MarketDataTools.class, RagTools.class, SearchTools.class,
        PythonSandboxTools.class, ListMyDataTool.class, PromoteDatasetTool.class, LoadToolGuideTool.class,
        RereadToolHandler.class, AgentRunEventService.class, ToolJobDispatchStore.class})
public class LangchainToolsConfiguration {

    @Bean
    ToolProvider langchainToolProvider(ToolRouter toolRouter,
                                       MarketDataTools marketDataTools,
                                       RagTools ragTools,
                                       SearchTools searchTools,
                                       PythonSandboxTools pythonSandboxTools,
                                       DatasetQueryTools datasetQueryTools,
                                       MarketDbQueryTools marketDbQueryTools,
                                       ListMyDataTool listMyDataTool,
                                       PromoteDatasetTool promoteDatasetTool,
                                       LoadToolGuideTool loadToolGuideTool,
                                       RereadToolHandler rereadToolHandler,
                                       ObjectMapper objectMapper,
                                       AgentRunEventService eventService,
                                       LangchainToolConcurrencyThrottle toolThrottle,
                                       ToolJobDispatchStore toolJobDispatchStore,
                                       ObjectProvider<PersistentSubAgentToolBridge> subAgentBridge,
                                       AgentPromptService promptService,
                                       ToolExecutorPromptPreparation promptPreparation,
                                       AgentRunMapper agentRunMapper,
                                       RootTreeCallBudget rootTreeCallBudget,
                                       SandboxFileTools sandboxFileTools) {
        return new ToolRouterToolProvider(
                toolRouter,
                marketDataTools,
                ragTools,
                searchTools,
                pythonSandboxTools,
                datasetQueryTools,
                marketDbQueryTools,
                listMyDataTool,
                promoteDatasetTool,
                loadToolGuideTool,
                rereadToolHandler,
                objectMapper,
                eventService,
                toolThrottle,
                toolJobDispatchStore,
                subAgentBridge,
                promptService,
                promptPreparation,
                agentRunMapper,
                rootTreeCallBudget,
                sandboxFileTools
        );
    }
}
