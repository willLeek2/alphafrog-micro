package world.willfrog.externalinfo.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.apache.dubbo.config.annotation.DubboService;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.externalinfo.idl.DubboExternalInfoDubboServiceTriple;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.GetTodayMarketNewsResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.MarketNewsItemMessage;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestChunk;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordMarkRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordMarkRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagUploadDocRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagUploadDocRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchModelSendBlock;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.WebSearchResponse;
import world.willfrog.externalinfo.ingestion.db.RagRecordListRequest;
import world.willfrog.externalinfo.ingestion.db.RagRecordMarkRequest;
import world.willfrog.externalinfo.ingestion.db.RagRecordService;
import world.willfrog.externalinfo.ingestion.oss.OssUploadService;
import world.willfrog.externalinfo.ingestion.oss.RagUploadDocRequest;
import world.willfrog.externalinfo.ingestion.qdrant.QdrantService;
import world.willfrog.externalinfo.ingestion.qdrant.RagIngestRequest;
import world.willfrog.externalinfo.retrieval.RagSearchServiceImpl;
import world.willfrog.externalinfo.search.WebSearchOrchestrator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@DubboService
@RequiredArgsConstructor
public class ExternalInfoDubboServiceImpl extends DubboExternalInfoDubboServiceTriple.ExternalInfoDubboServiceImplBase {

    private final MarketNewsService marketNewsService;
    private final RagSearchServiceImpl ragSearchService;
    private final WebSearchOrchestrator webSearchOrchestrator;
    private final QdrantService qdrantService;
    private final OssUploadService ossUploadService;
    private final RagRecordService ragRecordService;
    private final ObjectMapper objectMapper;

    @Override
    public GetTodayMarketNewsResponse getTodayMarketNews(GetTodayMarketNewsRequest request) {
        MarketNewsService.MarketNewsResult result = marketNewsService.getTodayMarketNews(new MarketNewsService.MarketNewsQuery(
                nvl(request.getProvider()),
                request.getLanguagesList(),
                request.getLimit(),
                nvl(request.getStartPublishedDate()),
                nvl(request.getEndPublishedDate())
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
            return RagIngestRpcResponse.newBuilder().setHttpStatus(400).setError("docId is required").build();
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
                    return RagIngestRpcResponse.newBuilder()
                            .setHttpStatus(400).setError("invalid chunk metadata_json").build();
                }
            }
            chunks.add(item);
        }
        httpRequest.setChunks(chunks);
        int upserted = qdrantService.upsert(httpRequest);
        return RagIngestRpcResponse.newBuilder()
                .setHttpStatus(200)
                .setDocId(request.getDocId())
                .setUpserted(upserted)
                .build();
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
            if (request.getLimit() > 0) {
                httpRequest.setLimit(request.getLimit());
            }
            httpRequest.setOffset(Math.max(0, request.getOffset()));
            httpRequest.setDateFrom(emptyToNull(request.getDateFrom()));
            httpRequest.setDateTo(emptyToNull(request.getDateTo()));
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

    private String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
