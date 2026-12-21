package world.willfrog.agentlangchain.tools;

import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.ToolProviderRequest;
import world.willfrog.agent.platform.context.AgentContext;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Maps LangChain4j invocation parameters to {@link AgentContext} for ToolRouter observability/budget.
 */
final class LangchainRunContextBridge {

    private LangchainRunContextBridge() {
    }

    static void apply(ToolProviderRequest request) {
        if (request == null) {
            return;
        }
        apply(request.invocationParameters());
    }

    static void apply(InvocationParameters parameters) {
        if (parameters == null) {
            return;
        }
        String runId = parameters.get(LangchainToolInvocationKeys.RUN_ID);
        if (runId != null) {
            AgentContext.setRunId(runId);
        }
        String userId = parameters.get(LangchainToolInvocationKeys.USER_ID);
        if (userId != null) {
            AgentContext.setUserId(userId);
        }
        Boolean webSearchEnabled = parameters.get(LangchainToolInvocationKeys.WEB_SEARCH_ENABLED);
        if (webSearchEnabled != null) {
            AgentContext.setWebSearchEnabled(webSearchEnabled);
        }
        Boolean smartRetrievalEnabled = parameters.get(LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED);
        if (smartRetrievalEnabled != null) {
            AgentContext.setSmartRetrievalEnabled(smartRetrievalEnabled);
        }
        // 只有调用参数里确实带了列表才覆盖线程上下文；参数缺失或为 null 时不覆盖已有来源限制。
        List<String> webSearchSources = sourceList(parameters.get(LangchainToolInvocationKeys.WEB_SEARCH_SOURCES));
        if (webSearchSources != null) {
            AgentContext.setWebSearchSources(webSearchSources);
        }
        List<String> retrievalSources = sourceList(parameters.get(LangchainToolInvocationKeys.RETRIEVAL_SOURCES));
        if (retrievalSources != null) {
            AgentContext.setRetrievalSources(retrievalSources);
        }
    }

    /**
     * 把调用参数里的来源清单转换成字符串列表；参数不是集合时返回 null，表示不覆盖已有上下文。
     * 显式空集合返回空列表，调用方据此清空已有来源限制。
     */
    private static List<String> sourceList(Object raw) {
        if (!(raw instanceof Collection<?> collection)) {
            return null;
        }
        List<String> result = new ArrayList<>();
        for (Object item : collection) {
            if (item == null) {
                continue;
            }
            String value = String.valueOf(item).trim();
            if (!value.isEmpty()) {
                result.add(value);
            }
        }
        return result;
    }
}
