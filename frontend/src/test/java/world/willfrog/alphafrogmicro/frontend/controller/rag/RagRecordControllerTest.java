package world.willfrog.alphafrogmicro.frontend.controller.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightItem;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcResponse;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 按指数成分股筛选在网关展开、日期换算口径与 stage 透传的控制器行为。
 */
@ExtendWith(MockitoExtension.class)
class RagRecordControllerTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter YYYYMMDD = DateTimeFormatter.BASIC_ISO_DATE;
    private static final long ONE_DAY_MS = 86_400_000L;

    @Mock
    private AdminUserAccessService adminUserAccessService;
    @Mock
    private ExternalInfoDubboService externalInfoDubboService;
    @Mock
    private DomesticIndexService domesticIndexService;
    @Mock
    private Authentication authentication;

    private RagRecordController controller;

    @BeforeEach
    void setUp() {
        when(adminUserAccessService.isActiveAdmin(authentication)).thenReturn(true);
        controller = new RagRecordController(adminUserAccessService, externalInfoDubboService, domesticIndexService);
    }

    private static long yyyymmddToMs(String yyyymmdd) {
        return LocalDate.parse(yyyymmdd, YYYYMMDD).atStartOfDay(ZONE).toInstant().toEpochMilli();
    }

    private static Map<String, Object> selectBody(List<String> indexCodes, String dateFrom, String dateTo) {
        Map<String, Object> conditions = Map.of("index_codes", indexCodes);
        if (dateFrom != null) {
            conditions = merge(conditions, "member_date_from", dateFrom);
        }
        if (dateTo != null) {
            conditions = merge(conditions, "member_date_to", dateTo);
        }
        return Map.of(
                "docType", "announcement",
                "tsCode", Map.of("type", "select", "conditions", conditions));
    }

    /** Map.of 不可变且键数受限，这里用 LinkedHashMap 组装条件。 */
    private static Map<String, Object> merge(Map<String, Object> base, String key, String value) {
        Map<String, Object> merged = new LinkedHashMap<>(base);
        merged.put(key, value);
        return merged;
    }

    private static DomesticIndexWeightByTsCodeAndDateRangeResponse weightResponse(String... conCodes) {
        DomesticIndexWeightByTsCodeAndDateRangeResponse.Builder builder =
                DomesticIndexWeightByTsCodeAndDateRangeResponse.newBuilder();
        for (String conCode : conCodes) {
            builder.addItems(DomesticIndexWeightItem.newBuilder().setConCode(conCode).build());
        }
        return builder.build();
    }

    @Test
    void selectExpandsIndexMembersMergesAndDedupesWithDateBoundary() {
        when(domesticIndexService.getDomesticIndexWeightByTsCodeAndDateRange(
                any(DomesticIndexWeightByTsCodeAndDateRangeRequest.class)))
                .thenAnswer(invocation -> {
                    DomesticIndexWeightByTsCodeAndDateRangeRequest request = invocation.getArgument(0);
                    if ("000300.SH".equals(request.getTsCode())) {
                        return weightResponse("600519.SH", "000858.SZ");
                    }
                    return weightResponse("600519.SH", "601318.SH");
                });
        when(externalInfoDubboService.ragListUnprocessed(any(RagRecordListRpcRequest.class)))
                .thenAnswer(invocation -> {
                    RagRecordListRpcRequest request = invocation.getArgument(0);
                    return RagRecordListRpcResponse.newBuilder()
                            .setHttpStatus(200)
                            .setCount(0)
                            .build();
                });

        // index_codes 里有重复的指数，逐个展开后合并去重
        ResponseEntity<?> response = controller.listUnprocessed(authentication,
                selectBody(List.of("000300.SH", "000905.SH", "000300.SH"), "20240101", "20240315"));

        assertEquals(200, response.getStatusCode().value());
        ArgumentCaptor<RagRecordListRpcRequest> listCaptor = ArgumentCaptor.forClass(RagRecordListRpcRequest.class);
        verify(externalInfoDubboService).ragListUnprocessed(listCaptor.capture());
        assertEquals("[\"600519.SH\",\"000858.SZ\",\"601318.SH\"]", listCaptor.getValue().getTsCodeJson());

        long expectedStart = yyyymmddToMs("20240101");
        long expectedEnd = yyyymmddToMs("20240315") + ONE_DAY_MS - 1;
        // 用独立算出的固定值再核一遍，避免测试和实现用同一个公式互相印证：
        // 2024-01-01 北京时间零点 = 2023-12-31T16:00:00Z = 1704038400000；
        // 2024-03-15 北京时间零点 = 2024-03-14T16:00:00Z = 1710432000000，加一天减一毫秒 = 1710518399999
        assertEquals(1704038400000L, expectedStart);
        assertEquals(1710518399999L, expectedEnd);
        ArgumentCaptor<DomesticIndexWeightByTsCodeAndDateRangeRequest> weightCaptor =
                ArgumentCaptor.forClass(DomesticIndexWeightByTsCodeAndDateRangeRequest.class);
        // 重复的指数按入参逐个调用，共 3 次
        verify(domesticIndexService, times(3)).getDomesticIndexWeightByTsCodeAndDateRange(weightCaptor.capture());
        for (DomesticIndexWeightByTsCodeAndDateRangeRequest request : weightCaptor.getAllValues()) {
            // 成分股接口是闭区间 BETWEEN：终点 = to 的零点毫秒 + 一天 - 1 毫秒
            assertEquals(expectedStart, request.getStartDate());
            assertEquals(expectedEnd, request.getEndDate());
        }
    }

    @Test
    void selectWithoutDatesQueriesFullHistory() {
        when(domesticIndexService.getDomesticIndexWeightByTsCodeAndDateRange(
                any(DomesticIndexWeightByTsCodeAndDateRangeRequest.class)))
                .thenReturn(weightResponse("600519.SH"));
        when(externalInfoDubboService.ragListUnprocessed(any(RagRecordListRpcRequest.class)))
                .thenAnswer(invocation -> RagRecordListRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .build());

        long before = System.currentTimeMillis();
        ResponseEntity<?> response = controller.listUnprocessed(authentication,
                selectBody(List.of("000300.SH"), null, null));
        long after = System.currentTimeMillis();

        assertEquals(200, response.getStatusCode().value());
        ArgumentCaptor<DomesticIndexWeightByTsCodeAndDateRangeRequest> weightCaptor =
                ArgumentCaptor.forClass(DomesticIndexWeightByTsCodeAndDateRangeRequest.class);
        verify(domesticIndexService).getDomesticIndexWeightByTsCodeAndDateRange(weightCaptor.capture());
        assertEquals(0L, weightCaptor.getValue().getStartDate());
        assertTrue(weightCaptor.getValue().getEndDate() >= before);
        assertTrue(weightCaptor.getValue().getEndDate() <= after);
    }

    @Test
    void selectWithOnlyDateToUsesBoundaryEndAndZeroStart() {
        when(domesticIndexService.getDomesticIndexWeightByTsCodeAndDateRange(
                any(DomesticIndexWeightByTsCodeAndDateRangeRequest.class)))
                .thenReturn(weightResponse("600519.SH"));
        when(externalInfoDubboService.ragListUnprocessed(any(RagRecordListRpcRequest.class)))
                .thenAnswer(invocation -> RagRecordListRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .build());

        controller.listUnprocessed(authentication, selectBody(List.of("000300.SH"), null, "20241231"));

        ArgumentCaptor<DomesticIndexWeightByTsCodeAndDateRangeRequest> weightCaptor =
                ArgumentCaptor.forClass(DomesticIndexWeightByTsCodeAndDateRangeRequest.class);
        verify(domesticIndexService).getDomesticIndexWeightByTsCodeAndDateRange(weightCaptor.capture());
        assertEquals(0L, weightCaptor.getValue().getStartDate());
        assertEquals(yyyymmddToMs("20241231") + ONE_DAY_MS - 1, weightCaptor.getValue().getEndDate());
    }

    @Test
    void selectWithOnlyDateFromUsesParsedStartAndCurrentEnd() {
        when(domesticIndexService.getDomesticIndexWeightByTsCodeAndDateRange(
                any(DomesticIndexWeightByTsCodeAndDateRangeRequest.class)))
                .thenReturn(weightResponse("600519.SH"));
        when(externalInfoDubboService.ragListUnprocessed(any(RagRecordListRpcRequest.class)))
                .thenAnswer(invocation -> RagRecordListRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .build());

        long before = System.currentTimeMillis();
        controller.listUnprocessed(authentication, selectBody(List.of("000300.SH"), "20240101", null));
        long after = System.currentTimeMillis();

        ArgumentCaptor<DomesticIndexWeightByTsCodeAndDateRangeRequest> weightCaptor =
                ArgumentCaptor.forClass(DomesticIndexWeightByTsCodeAndDateRangeRequest.class);
        verify(domesticIndexService).getDomesticIndexWeightByTsCodeAndDateRange(weightCaptor.capture());
        assertEquals(yyyymmddToMs("20240101"), weightCaptor.getValue().getStartDate());
        assertTrue(weightCaptor.getValue().getEndDate() >= before);
        assertTrue(weightCaptor.getValue().getEndDate() <= after);
    }

    @Test
    void selectWithEmptyConstituentsPassesEmptyArray() {
        when(domesticIndexService.getDomesticIndexWeightByTsCodeAndDateRange(
                any(DomesticIndexWeightByTsCodeAndDateRangeRequest.class)))
                .thenReturn(weightResponse());
        when(externalInfoDubboService.ragListUnprocessed(any(RagRecordListRpcRequest.class)))
                .thenAnswer(invocation -> RagRecordListRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .build());

        ResponseEntity<?> response = controller.listUnprocessed(authentication,
                selectBody(List.of("000300.SH"), null, null));

        assertEquals(200, response.getStatusCode().value());
        ArgumentCaptor<RagRecordListRpcRequest> listCaptor = ArgumentCaptor.forClass(RagRecordListRpcRequest.class);
        verify(externalInfoDubboService).ragListUnprocessed(listCaptor.capture());
        assertEquals("[]", listCaptor.getValue().getTsCodeJson());
    }

    @Test
    void selectWithoutIndexCodesReturns400() {
        Map<String, Object> body = Map.of(
                "docType", "announcement",
                "tsCode", Map.of("type", "select", "conditions", Map.of("member_date_from", "20240101")));

        ResponseEntity<?> response = controller.listUnprocessed(authentication, body);

        assertEquals(400, response.getStatusCode().value());
        verifyNoInteractions(externalInfoDubboService, domesticIndexService);
    }

    @Test
    void selectWithMalformedDateReturns400() {
        ResponseEntity<?> response = controller.listUnprocessed(authentication,
                selectBody(List.of("000300.SH"), "202401", null));

        assertEquals(400, response.getStatusCode().value());
        verifyNoInteractions(externalInfoDubboService, domesticIndexService);
    }

    @Test
    void indexMemberFetchFailureReturns500NotEmptyConstituents() {
        when(domesticIndexService.getDomesticIndexWeightByTsCodeAndDateRange(
                any(DomesticIndexWeightByTsCodeAndDateRangeRequest.class)))
                .thenThrow(new RuntimeException("dubbo timeout"));

        ResponseEntity<?> response = controller.listUnprocessed(authentication,
                selectBody(List.of("000300.SH"), null, null));

        assertEquals(500, response.getStatusCode().value());
        assertEquals(Map.of("error", "获取指数成分股失败"), response.getBody());
        verify(externalInfoDubboService, never()).ragListUnprocessed(any(RagRecordListRpcRequest.class));
    }

    @Test
    void nonSelectTsCodePassesThroughUnchanged() {
        when(externalInfoDubboService.ragListUnprocessed(any(RagRecordListRpcRequest.class)))
                .thenAnswer(invocation -> RagRecordListRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .build());

        ResponseEntity<?> response = controller.listUnprocessed(authentication,
                Map.of("docType", "announcement", "tsCode", "600519.SH"));

        assertEquals(200, response.getStatusCode().value());
        verifyNoInteractions(domesticIndexService);
        ArgumentCaptor<RagRecordListRpcRequest> listCaptor = ArgumentCaptor.forClass(RagRecordListRpcRequest.class);
        verify(externalInfoDubboService).ragListUnprocessed(listCaptor.capture());
        assertEquals("\"600519.SH\"", listCaptor.getValue().getTsCodeJson());
    }

    @Test
    void stagePassesThroughToRpcRequest() {
        when(externalInfoDubboService.ragListUnprocessed(any(RagRecordListRpcRequest.class)))
                .thenAnswer(invocation -> RagRecordListRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .build());

        controller.listUnprocessed(authentication, Map.of("docType", "announcement", "stage", "uploaded"));
        ArgumentCaptor<RagRecordListRpcRequest> uploadedCaptor = ArgumentCaptor.forClass(RagRecordListRpcRequest.class);
        verify(externalInfoDubboService).ragListUnprocessed(uploadedCaptor.capture());
        assertEquals("uploaded", uploadedCaptor.getValue().getStage());

        controller.listUnprocessed(authentication, Map.of("docType", "announcement"));
        ArgumentCaptor<RagRecordListRpcRequest> blankCaptor = ArgumentCaptor.forClass(RagRecordListRpcRequest.class);
        verify(externalInfoDubboService, times(2)).ragListUnprocessed(blankCaptor.capture());
        assertEquals("", blankCaptor.getAllValues().get(1).getStage());
    }
}
