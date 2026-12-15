package world.willfrog.agentlangchain.tools;

/**
 * InvocationParameters keys for wiring run context into {@link ToolRouterToolProvider}.
 */
public final class LangchainToolInvocationKeys {

    public static final String RUN_ID = "agent.runId";
    public static final String USER_ID = "agent.userId";
    public static final String WEB_SEARCH_ENABLED = "agent.webSearchEnabled";
    public static final String CODE_INTERPRETER_ENABLED = "agent.codeInterpreterEnabled";
    /** 本轮是否开启智能检索（知识库检索）。 */
    public static final String SMART_RETRIEVAL_ENABLED = "agent.smartRetrievalEnabled";
    /** 本轮允许使用的网页搜索渠道标识清单。 */
    public static final String WEB_SEARCH_SOURCES = "agent.webSearchSources";
    /** 本轮允许使用的知识库文档类型清单。 */
    public static final String RETRIEVAL_SOURCES = "agent.retrievalSources";

    private LangchainToolInvocationKeys() {
    }
}
