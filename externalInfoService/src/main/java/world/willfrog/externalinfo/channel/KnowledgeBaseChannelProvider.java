package world.willfrog.externalinfo.channel;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.externalinfo.config.RagFeatureSwitch;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.qdrant.QdrantService;
import world.willfrog.externalinfo.retrieval.RagSearchServiceImpl;

import java.util.ArrayList;
import java.util.List;

/**
 * 内置知识库渠道提供者：按文档类型暴露公告与研报两个渠道。
 *
 * <p>知识库完全关闭（总开关关闭且白名单为空）时不列出渠道、也不探测向量库，
 * 保证对向量库零访问。未完全关闭时，是否可用反映 Qdrant 索引中该文档类型的实时
 * 数据状态；执行查询时服务端再按请求里的 user_id 做一次放行兜底判断（与
 * WebSearchOrchestrator 预查口径一致），检索返回的错误码原样作为失败结果带出。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeBaseChannelProvider implements InformationChannelProvider {

    public static final String DOC_TYPE_ANNOUNCEMENT = "announcement";
    public static final String DOC_TYPE_RESEARCH_REPORT = "research_report";
    public static final String PERMISSION_KEY = "allowedRetrievalSources";
    private static final String CREDIT_HINT = "按文档类型单次检索计费";

    private final QdrantService qdrantService;
    private final RagSearchServiceImpl ragSearchService;
    private final RagFeatureSwitch ragFeatureSwitch;

    @Override
    public ChannelFamily family() {
        return ChannelFamily.KNOWLEDGE_BASE;
    }

    @Override
    public boolean isEnabledByConfig() {
        // 完全关闭时按未启用处理；否则保持既有语义：是否向账号开放由知道账号身份的调用方决定。
        return !ragFullyClosed();
    }

    @Override
    public List<DynamicChannelDescriptor> discoverChannels() {
        if (ragFullyClosed()) {
            log.info("知识库完全关闭，渠道目录不列出知识库渠道，也不探测向量库");
            return List.of();
        }
        List<DynamicChannelDescriptor> channels = new ArrayList<>();
        channels.add(buildDescriptor(
                DOC_TYPE_ANNOUNCEMENT,
                "上市公司公告",
                "沪深港公告原文",
                5));
        channels.add(buildDescriptor(
                DOC_TYPE_RESEARCH_REPORT,
                "券商研究报告",
                "行业与公司研报",
                10));
        return List.copyOf(channels);
    }

    private DynamicChannelDescriptor buildDescriptor(String docType, String name, String desc, int cost) {
        boolean available = probeDocType(docType);
        return new DynamicChannelDescriptor(
                docType,
                ChannelFamily.KNOWLEDGE_BASE,
                ChannelScopeType.DOC_TYPE,
                name,
                desc,
                available,
                CREDIT_HINT,
                PERMISSION_KEY,
                cost,
                List.of(docType)
        );
    }

    private boolean probeDocType(String docType) {
        if (qdrantService == null) {
            return false;
        }
        try {
            return qdrantService.hasIndexedDocType(docType);
        } catch (Exception e) {
            log.warn("探测知识库文档类型索引失败，按不可用处理: docType={}, error={}", docType, e.getMessage());
            return false;
        }
    }

    /**
     * 知识库是否完全关闭（总开关关闭且白名单为空）。开关对象不可用时按完全关闭处理，
     * 和 WebSearchOrchestrator 的方向一致：拿不到开关就不展示、不访问向量库（生产中开关总会注入，
     * 这里只是测试或装配异常时的保守方向）。
     */
    private boolean ragFullyClosed() {
        return ragFeatureSwitch == null || ragFeatureSwitch.isFullyClosed();
    }

    @Override
    public ChannelQueryResult execute(ChannelQueryRequest request) {
        if (request == null) {
            return ChannelQueryResult.failure("INVALID_REQUEST", "知识库渠道查询请求为空");
        }
        // 与 WebSearchOrchestrator 预查同一口径的用户放行判断：完全关闭、白名单外账号、
        // 或未带账号且总开关关闭时，一律不触达检索，按功能未开放失败返回
        if (!queryAllowedForUser(request)) {
            log.info("知识库渠道不放行本次查询: channelId={}, userId={}", request.channelId(), request.userId());
            return ChannelQueryResult.failure(RagErrorCodes.RAG_FEATURE_DISABLED,
                    "知识库功能未开放（总开关关闭且该账号未在白名单）");
        }
        try {
            List<String> docTypes = normalizeDocTypes(request.docTypes());
            if (docTypes.isEmpty() && !request.docType().isBlank()) {
                docTypes = List.of(request.docType().trim());
            }
            RagSearchRequest.Builder builder = RagSearchRequest.newBuilder()
                    .setQueryText(request.query())
                    .setTsCode(request.tsCode())
                    .setIndName(request.indName())
                    .setTopK(request.topK());
            if (!request.docType().isBlank()) {
                builder.setDocType(request.docType().trim());
            }
            if (!docTypes.isEmpty()) {
                builder.addAllDocTypes(docTypes);
            }
            RagSearchResponse response = ragSearchService.ragSearch(builder.build());
            if (response == null) {
                return ChannelQueryResult.failure("KNOWLEDGE_BASE_SEARCH_FAILED", "知识库检索未返回结果");
            }
            // 检索带错误码表示本次没有真正执行检索（完全关闭、向量化失败、向量库不可用等），
            // 按失败返回并原样带出错误码与说明，不能再包成 total=0 的成功结果
            if (!response.getErrorCode().isEmpty()) {
                log.warn("知识库渠道检索返回错误: channelId={}, errorCode={}, error={}",
                        request.channelId(), response.getErrorCode(), response.getErrorMessage());
                return ChannelQueryResult.failure(response.getErrorCode(), response.getErrorMessage());
            }
            return ChannelQueryResult.success(response);
        } catch (Exception e) {
            log.warn("知识库渠道执行失败: error={}", e.getMessage());
            return ChannelQueryResult.failure("KNOWLEDGE_BASE_SEARCH_FAILED",
                    "知识库检索执行失败: " + safeMessage(e));
        }
    }

    /**
     * 判断该请求是否放行知识库检索，与 WebSearchOrchestrator 的预查口径一致：
     * 开关对象不可用按不放行；请求带 user_id 时按「总开关为真或该用户在白名单」判断；
     * user_id 为空时只有总开关为真才放行。
     */
    private boolean queryAllowedForUser(ChannelQueryRequest request) {
        if (ragFeatureSwitch == null) {
            return false;
        }
        String userId = request.userId();
        if (userId == null || userId.isBlank()) {
            return ragFeatureSwitch.isFeatureEnabled();
        }
        return ragFeatureSwitch.isOpenFor(userId.trim());
    }

    private static List<String> normalizeDocTypes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                String value = item.trim();
                if (!cleaned.contains(value)) {
                    cleaned.add(value);
                }
            }
        }
        return cleaned;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
