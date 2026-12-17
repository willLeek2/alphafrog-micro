package world.willfrog.externalinfo.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.externalinfo.idl.DubboExternalInfoDubboServiceTriple;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.MarketNewsItemMessage;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestChunk;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordMarkRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordMarkRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagUploadDocRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagUploadDocRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.ResolveDocumentSourceRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ResolveDocumentSourceResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchModelSendBlock;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.externalinfo.channel.ChannelCatalogRegistry;
import world.willfrog.externalinfo.channel.ChannelFamily;
import world.willfrog.externalinfo.channel.DynamicChannelDescriptor;
import world.willfrog.externalinfo.config.DocumentSourceProperties;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.RagOperationException;
import world.willfrog.externalinfo.ingestion.db.RagRecordListRequest;
import world.willfrog.externalinfo.ingestion.db.RagRecordMarkRequest;
import world.willfrog.externalinfo.ingestion.db.RagRecordService;
import world.willfrog.externalinfo.ingestion.oss.OssUploadService;
import world.willfrog.externalinfo.ingestion.oss.RagUploadDocRequest;
import world.willfrog.externalinfo.ingestion.qdrant.QdrantService;
import world.willfrog.externalinfo.ingestion.qdrant.RagIngestRequest;
import world.willfrog.externalinfo.reconciliation.RagReconcileService;
import world.willfrog.externalinfo.retrieval.RagSearchServiceImpl;
import world.willfrog.externalinfo.search.WebSearchOrchestrator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@DubboService
@Slf4j
public class ExternalInfoDubboServiceImpl extends DubboExternalInfoDubboServiceTriple.ExternalInfoDubboServiceImplBase {

    private final MarketNewsService marketNewsService;
    private final RagSearchServiceImpl ragSearchService;
    private final WebSearchOrchestrator webSearchOrchestrator;
    private final QdrantService qdrantService;
    private final OssUploadService ossUploadService;
    private final RagRecordService ragRecordService;
    private final ObjectMapper objectMapper;
    private final ChannelCatalogRegistry channelCatalogRegistry;
    private final DocumentSourceProperties documentSourceProperties;
    private final RagReconcileService ragReconcileService;

    @Autowired
    public ExternalInfoDubboServiceImpl(MarketNewsService marketNewsService,
                                        RagSearchServiceImpl ragSearchService,
                                        WebSearchOrchestrator webSearchOrchestrator,
                                        QdrantService qdrantService,
                                        OssUploadService ossUploadService,
                                        RagRecordService ragRecordService,
                                        ObjectMapper objectMapper,
                                        ChannelCatalogRegistry channelCatalogRegistry,
                                        DocumentSourceProperties documentSourceProperties,
                                        RagReconcileService ragReconcileService) {
        this.marketNewsService = marketNewsService;
        this.ragSearchService = ragSearchService;
        this.webSearchOrchestrator = webSearchOrchestrator;
        this.qdrantService = qdrantService;
        this.ossUploadService = ossUploadService;
        this.ragRecordService = ragRecordService;
        this.objectMapper = objectMapper;
        this.channelCatalogRegistry = channelCatalogRegistry;
        this.documentSourceProperties = documentSourceProperties;
        this.ragReconcileService = ragReconcileService;
    }

    /** 兼容旧的 7 参数构造方式，渠道目录、文档来源配置与对账服务为空时相关方法按空结果处理。 */
    public ExternalInfoDubboServiceImpl(MarketNewsService marketNewsService,
                                        RagSearchServiceImpl ragSearchService,
                                        WebSearchOrchestrator webSearchOrchestrator,
                                        QdrantService qdrantService,
                                        OssUploadService ossUploadService,
                                        RagRecordService ragRecordService,
                                        ObjectMapper objectMapper) {
        this(marketNewsService, ragSearchService, webSearchOrchestrator, qdrantService,
                ossUploadService, ragRecordService, objectMapper, null, null, null);
    }

    @Override
    public GetTodayMarketNewsResponse getTodayMarketNews(GetTodayMarketNewsRequest request) {
        MarketNewsService.MarketNewsResult result = marketNewsService.getTodayMarketNews(new MarketNewsService.MarketNewsQuery(
                nvl(request.getProvider()),
                request.getLanguagesList(),
                request.getLimit(),
                nvl(request.getStartPublishedDate()),
                nvl(request.getEndPublishedDate()),
                request.getTickersList(),
                request.getTagsList()
        ));

        GetTodayMarketNewsResponse.Builder builder = GetTodayMarketNewsResponse.newBuilder()
                .setUpdatedAt(nvl(result.updatedAt()))
                .setProvider(nvl(result.provider()));
        if (result.items() != null) {
            for (MarketNewsService.MarketNewsItem item : result.items()) {
                if (item == null) {
                    continue;
                }
                builder.addData(MarketNewsItemMessage.newBuilder()
                        .setId(nvl(item.id()))
                        .setTimestamp(nvl(item.timestamp()))
                        .setTitle(nvl(item.title()))
                        .setSource(nvl(item.source()))
                        .setCategory(nvl(item.category()))
                        .setUrl(nvl(item.url()))
                        .build());
            }
        }
        return builder.build();
    }

    private String nvl(String value) {
        return value == null ? "" : value;
    }

    @Override
    public RagSearchResponse ragSearch(RagSearchRequest request) {
        return ragSearchService.ragSearch(request);
    }

    @Override
    public WebSearchResponse webSearch(WebSearchRequest request) {
        try {
            return webSearchOrchestrator.search(request);
        } catch (RuntimeException failure) {
            ModelSendBlocked blocked = ModelSendBlocks.find(failure).orElse(null);
            if (blocked == null) throw failure;
            return WebSearchResponse.newBuilder().setOk(false).setErrorCode(blocked.code())
                    .setErrorMessage(blocked.reason()).setModelSendBlock(WebSearchModelSendBlock.newBuilder()
                            .setCode(blocked.code()).setReason(blocked.reason())
                            .setRacingCode(blocked.racingFailure().code())
                            .setRacingReasonCode(blocked.racingFailure().reasonCode())
                            .putAllObjectLocator(blocked.racingFailure().objectLocator())).build();
        }
    }

    @Override
    public RagIngestRpcResponse ragIngest(RagIngestRpcRequest request) {
        if (request.getDocId().isBlank()) {
            return ingestFailure(400, RagErrorCodes.INVALID_REQUEST, "docId is required", "", 0);
        }
        RagIngestRequest httpRequest = new RagIngestRequest();
        httpRequest.setDocId(request.getDocId());
        httpRequest.setDocType(emptyToNull(request.getDocType()));
        List<RagIngestRequest.ChunkItem> chunks = new ArrayList<>();
        for (RagIngestChunk chunk : request.getChunksList()) {
            RagIngestRequest.ChunkItem item = new RagIngestRequest.ChunkItem();
            item.setText(emptyToNull(chunk.getText()));
            item.setEmbedding(chunk.getEmbeddingList());
            if (!chunk.getMetadataJson().isBlank()) {
                try {
                    item.setMetadata(objectMapper.readValue(chunk.getMetadataJson(), new TypeReference<>() { }));
                } catch (JsonProcessingException e) {
                    return ingestFailure(400, RagErrorCodes.INVALID_REQUEST,
                            "invalid chunk metadata_json", request.getDocId(), 0);
                }
            }
            chunks.add(item);
        }
        httpRequest.setChunks(chunks);
        try {
            int upserted = qdrantService.upsert(httpRequest);
            if (upserted < chunks.size()) {
                // 理论上 upsert 要么全写入要么抛错；出现部分写入按写入不完整如实上报
                return ingestFailure(502, RagErrorCodes.VECTOR_STORE_WRITE_INCOMPLETE,
                        "requested " + chunks.size() + " chunks but upserted " + upserted,
                        request.getDocId(), upserted);
            }
            return RagIngestRpcResponse.newBuilder()
                    .setHttpStatus(200)
                    .setDocId(request.getDocId())
                    .setUpserted(upserted)
                    .build();
        } catch (RagOperationException e) {
            log.warn("[ExternalInfoDubboServiceImpl] ragIngest 写入失败: docId={}, errorCode={}, error={}",
                    request.getDocId(), e.getErrorCode(), e.getMessage());
            return ingestFailure(e.getHttpStatus(), e.getErrorCode(), e.getMessage(),
                    request.getDocId(), 0);
        } catch (Exception e) {
            log.error("[ExternalInfoDubboServiceImpl] ragIngest 未分类异常: docId={}", request.getDocId(), e);
            return ingestFailure(500, RagErrorCodes.INTERNAL,
                    "internal error: " + e.getMessage(), request.getDocId(), 0);
        }
    }

    /** 按错误码与 HTTP 状态码构造 ragIngest 的失败响应。 */
    private static RagIngestRpcResponse ingestFailure(int httpStatus, String errorCode, String error,
                                                      String docId, int upserted) {
        RagIngestRpcResponse.Builder builder = RagIngestRpcResponse.newBuilder()
                .setHttpStatus(httpStatus)
                .setErrorCode(errorCode)
                .setError(error == null ? "" : error);
        if (docId != null && !docId.isBlank()) {
            builder.setDocId(docId);
        }
        if (upserted > 0) {
            builder.setUpserted(upserted);
        }
        return builder.build();
    }

    @Override
    public RagUploadDocRpcResponse ragUploadDoc(RagUploadDocRpcRequest request) {
        if (request.getContent().isBlank()) {
            return RagUploadDocRpcResponse.newBuilder().setHttpStatus(400).setError("content is required").build();
        }
        if (request.getDocType().isBlank()) {
            return RagUploadDocRpcResponse.newBuilder().setHttpStatus(400).setError("docType is required").build();
        }
        if (request.getDate().isBlank()) {
            return RagUploadDocRpcResponse.newBuilder().setHttpStatus(400).setError("date is required").build();
        }
        if (request.getTitle().isBlank()) {
            return RagUploadDocRpcResponse.newBuilder().setHttpStatus(400).setError("title is required").build();
        }
        RagUploadDocRequest httpRequest = new RagUploadDocRequest();
        httpRequest.setDocType(request.getDocType());
        httpRequest.setTsCode(emptyToNull(request.getTsCode()));
        httpRequest.setDate(request.getDate());
        httpRequest.setTitle(request.getTitle());
        httpRequest.setContent(request.getContent());
        httpRequest.setFileExtension(emptyToNull(request.getFileExtension()));
        String ossKey = ossUploadService.uploadDoc(httpRequest);
        return RagUploadDocRpcResponse.newBuilder().setHttpStatus(200).setOssKey(nvl(ossKey)).build();
    }

    @Override
    public RagRecordListRpcResponse ragListUnprocessed(RagRecordListRpcRequest request) {
        if (request.getDocType().isBlank()) {
            return RagRecordListRpcResponse.newBuilder().setHttpStatus(400).setError("docType is required").build();
        }
        try {
            RagRecordListRequest httpRequest = new RagRecordListRequest();
            httpRequest.setDocType(request.getDocType());
            // proto 的 int32 默认值 0 表示「调用方没有指定」，此时不设置、由服务层取默认 50；
            // 也就是说这条接口无法表达「只数数、返回 0 条」，需要计数的调用方请用对账接口
            if (request.getLimit() > 0) {
                httpRequest.setLimit(request.getLimit());
            }
            httpRequest.setOffset(Math.max(0, request.getOffset()));
            httpRequest.setDateFrom(emptyToNull(request.getDateFrom()));
            httpRequest.setDateTo(emptyToNull(request.getDateTo()));
            httpRequest.setStage(emptyToNull(request.getStage()));
            if (!request.getTsCodeJson().isBlank()) {
                httpRequest.setTsCode(objectMapper.readValue(request.getTsCodeJson(), Object.class));
            }
            if (!request.getTitlePatternsList().isEmpty()) {
                httpRequest.setTitlePatterns(request.getTitlePatternsList());
            }
            if (!request.getTitleMatchJson().isBlank()) {
                httpRequest.setTitleMatch(objectMapper.readValue(request.getTitleMatchJson(), new TypeReference<>() { }));
            }
            List<Map<String, Object>> records = ragRecordService.findUnprocessed(httpRequest);
            return RagRecordListRpcResponse.newBuilder()
                    .setHttpStatus(200)
                    .setDocType(request.getDocType())
                    .setCount(records.size())
                    .setRecordsJson(objectMapper.writeValueAsString(records))
                    .build();
        } catch (IllegalArgumentException e) {
            return RagRecordListRpcResponse.newBuilder().setHttpStatus(400).setError(nvl(e.getMessage())).build();
        } catch (Exception e) {
            return RagRecordListRpcResponse.newBuilder().setHttpStatus(500).setError("internal error").build();
        }
    }

    @Override
    public RagRecordMarkRpcResponse ragMarkOssUploaded(RagRecordMarkRpcRequest request) {
        return markRecords(request, true);
    }

    @Override
    public RagRecordMarkRpcResponse ragMarkVectorized(RagRecordMarkRpcRequest request) {
        return markRecords(request, false);
    }

    private RagRecordMarkRpcResponse markRecords(RagRecordMarkRpcRequest request, boolean oss) {
        try {
            RagRecordMarkRequest httpRequest = new RagRecordMarkRequest();
            httpRequest.setDocType(emptyToNull(request.getDocType()));
            httpRequest.setRecordId(request.getRecordId() == 0 ? null : request.getRecordId());
            httpRequest.setOssKey(emptyToNull(request.getOssKey()));
            int affected = oss ? ragRecordService.markOssUploaded(httpRequest)
                    : ragRecordService.markVectorized(httpRequest);
            return RagRecordMarkRpcResponse.newBuilder()
                    .setHttpStatus(200)
                    .setRecordId(request.getRecordId())
                    .setAffected(affected)
                    .build();
        } catch (IllegalArgumentException e) {
            return RagRecordMarkRpcResponse.newBuilder().setHttpStatus(400).setError(nvl(e.getMessage())).build();
        } catch (Exception e) {
            return RagRecordMarkRpcResponse.newBuilder().setHttpStatus(500).setError("internal error").build();
        }
    }

    @Override
    public RagReadDocumentRpcResponse ragReadDocument(RagReadDocumentRpcRequest request) {
        String ossKey = request == null ? "" : nvl(request.getOssKey()).trim();
        if (ossKey.isEmpty()) {
            return RagReadDocumentRpcResponse.newBuilder()
                    .setHttpStatus(400)
                    .setErrorCode(RagErrorCodes.INVALID_REQUEST)
                    .setError("oss_key is required")
                    .build();
        }
        try {
            OssUploadService.OssReadResult result =
                    ossUploadService.readObject(ossKey, request.getOffset(), request.getLimit());
            return RagReadDocumentRpcResponse.newBuilder()
                    .setHttpStatus(200)
                    .setContent(result.content())
                    .setOffset(result.offset())
                    .setNextOffset(result.nextOffset())
                    .setTotalLength(result.totalLength())
                    .setTruncated(result.truncated())
                    .build();
        } catch (RagOperationException e) {
            log.warn("[ExternalInfoDubboServiceImpl] ragReadDocument 失败: ossKey={}, errorCode={}, error={}",
                    ossKey, e.getErrorCode(), e.getMessage());
            return RagReadDocumentRpcResponse.newBuilder()
                    .setHttpStatus(e.getHttpStatus())
                    .setErrorCode(e.getErrorCode())
                    .setError(nvl(e.getMessage()))
                    .build();
        } catch (Exception e) {
            log.error("[ExternalInfoDubboServiceImpl] ragReadDocument 未分类异常: ossKey={}", ossKey, e);
            return RagReadDocumentRpcResponse.newBuilder()
                    .setHttpStatus(500)
                    .setErrorCode(RagErrorCodes.INTERNAL)
                    .setError("internal error")
                    .build();
        }
    }

    @Override
    public RagReconcileRpcResponse ragReconcile(RagReconcileRpcRequest request) {
        if (ragReconcileService == null) {
            return RagReconcileRpcResponse.newBuilder()
                    .setHttpStatus(500)
                    .setError("reconcile service unavailable")
                    .build();
        }
        try {
            return ragReconcileService.reconcile();
        } catch (Exception e) {
            log.error("[ExternalInfoDubboServiceImpl] ragReconcile 对账失败: {}", e.getMessage(), e);
            return RagReconcileRpcResponse.newBuilder()
                    .setHttpStatus(500)
                    .setError("reconcile failed: " + e.getMessage())
                    .build();
        }
    }

    @Override
    public ListExternalChannelsResponse listExternalChannels(ListExternalChannelsRequest request) {
        ListExternalChannelsResponse.Builder builder = ListExternalChannelsResponse.newBuilder();
        if (channelCatalogRegistry == null) {
            return builder.build();
        }
        String familyWire = request == null ? "" : nvl(request.getChannelFamily()).trim();
        List<DynamicChannelDescriptor> channels;
        try {
            if (familyWire.isEmpty()) {
                channels = channelCatalogRegistry.listAllChannels();
            } else {
                ChannelFamily family = ChannelFamily.fromWire(familyWire);
                if (family == null) {
                    log.warn("列表外部渠道时收到未知的渠道大类: {}", familyWire);
                    return builder.build();
                }
                channels = channelCatalogRegistry.listChannels(family);
            }
        } catch (RuntimeException e) {
            log.warn("列表外部渠道失败: error={}", e.getMessage());
            throw new IllegalStateException("列表外部渠道失败", e);
        }
        if (channels != null) {
            for (DynamicChannelDescriptor channel : channels) {
                if (channel == null) {
                    continue;
                }
                builder.addChannels(toProtoDescriptor(channel));
            }
        }
        return builder.build();
    }

    private world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor toProtoDescriptor(
            DynamicChannelDescriptor channel) {
        return world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor.newBuilder()
                .setChannelId(nvl(channel.channelId()))
                .setChannelFamily(channel.channelFamily() == null ? "" : channel.channelFamily().name())
                .setScopeType(channel.scopeType() == null ? "" : channel.scopeType().wireValue())
                .setName(nvl(channel.name()))
                .setDesc(nvl(channel.desc()))
                .setAvailable(channel.available())
                .setCreditHint(nvl(channel.creditHint()))
                .setRequiredPermissionKey(nvl(channel.requiredPermissionKey()))
                .setCost(Math.max(0, channel.cost()))
                .addAllDocTypes(channel.docTypes())
                .build();
    }

    @Override
    public ResolveDocumentSourceResponse resolveDocumentSource(ResolveDocumentSourceRequest request) {
        String ossUrl = request == null ? "" : nvl(request.getOssUrl()).trim();
        if (ossUrl.isEmpty()) {
            return ResolveDocumentSourceResponse.newBuilder().build();
        }
        // 1. 优先查数据库记录，命中直接返回记录所属文档类型
        if (ragRecordService != null) {
            try {
                Optional<String> recordDocType = ragRecordService.findDocTypeByOssUrl(ossUrl);
                if (recordDocType != null && recordDocType.isPresent()
                        && !recordDocType.get().isBlank()) {
                    return ResolveDocumentSourceResponse.newBuilder()
                            .setDocType(recordDocType.get().trim())
                            .setResolvedBy("record")
                            .build();
                }
            } catch (Exception e) {
                log.warn("按原文地址查询文档记录失败，继续按前缀推断: ossUrl={}, error={}",
                        ossUrl, e.getMessage());
            }
        }
        // 2. 数据库未命中时按配置的前缀规则顺序推断
        List<DocumentSourceProperties.PrefixRule> rules = documentSourceProperties == null
                ? DocumentSourceProperties.defaultPrefixes()
                : documentSourceProperties.effectivePrefixes();
        for (DocumentSourceProperties.PrefixRule rule : rules) {
            if (rule == null) {
                continue;
            }
            String prefix = rule.getPrefix();
            String docType = rule.getDocType();
            if (prefix != null && !prefix.isBlank()
                    && docType != null && !docType.isBlank()
                    && ossUrl.contains(prefix.trim())) {
                return ResolveDocumentSourceResponse.newBuilder()
                        .setDocType(docType.trim())
                        .setResolvedBy("prefix")
                        .build();
            }
        }
        return ResolveDocumentSourceResponse.newBuilder().build();
    }

    private String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
