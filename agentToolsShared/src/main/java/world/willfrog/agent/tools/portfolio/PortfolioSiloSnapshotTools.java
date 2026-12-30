package world.willfrog.agent.tools.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.tools.prompt.ProducerPromptTexts;
import world.willfrog.alphafrogmicro.portfolio.idl.GetPortfolioRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioDubboService;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.SiloMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.ValuationPositionMessage;
import world.willfrog.alphafrogmicro.portfolioservice.PortfolioRpcMarkers;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 读取投资组合某一分仓在指定估值日的现金与持仓快照。只走组合服务已有的分仓列表与估值接口。
 */
@Component
@Slf4j
public class PortfolioSiloSnapshotTools {

    static final String TOOL = "getPortfolioSiloSnapshot";
    private static final DateTimeFormatter COMPACT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE;

    private final ObjectMapper objectMapper;

    @DubboReference(timeout = 30_000, check = false)
    private PortfolioDubboService portfolioDubboService;

    @Autowired
    public PortfolioSiloSnapshotTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    PortfolioSiloSnapshotTools(ObjectMapper objectMapper, PortfolioDubboService portfolioDubboService) {
        this.objectMapper = objectMapper;
        this.portfolioDubboService = portfolioDubboService;
    }

    @Tool
    public String getPortfolioSiloSnapshot(String portfolioId, String silo, String date) {
        String userId = AgentContext.getUserId();
        if (userId == null || userId.isBlank()) {
            return fail("SNAPSHOT_PORTFOLIO_NOT_FOUND", "当前运行没有用户标识，无法读取组合", Map.of());
        }
        Long id = parsePortfolioId(portfolioId);
        if (id == null) {
            return fail("SNAPSHOT_PORTFOLIO_NOT_FOUND", "portfolioId 必须是正整数",
                    Map.of("portfolioId", nvl(portfolioId)));
        }
        String normalizedDate;
        try {
            normalizedDate = normalizeDate(date);
        } catch (IllegalArgumentException invalid) {
            return fail("SNAPSHOT_DATE_INVALID", invalid.getMessage(), Map.of("date", nvl(date)));
        }
        if (portfolioDubboService == null) {
            log.warn("组合分仓快照下游不可用 portfolioId={} silo={} asOfDate={} summary={}",
                    id, wantedSiloOrEmpty(silo), nvl(normalizedDate), "组合服务未装配");
            return fail("SNAPSHOT_DOWNSTREAM_UNAVAILABLE", "组合服务未装配",
                    Map.of("portfolioId", id, "silo", wantedSiloOrEmpty(silo), "asOfDate", nvl(normalizedDate)));
        }
        PortfolioMessage portfolio;
        try {
            portfolio = portfolioDubboService.getPortfolio(GetPortfolioRequest.newBuilder()
                    .setUserId(userId)
                    .setId(id)
                    .build());
        } catch (RuntimeException failure) {
            return failGetPortfolio(failure, id, wantedSiloOrEmpty(silo), nvl(normalizedDate));
        }
        if (portfolio == null || portfolio.getId() == 0L) {
            return fail("SNAPSHOT_PORTFOLIO_NOT_FOUND", "组合不存在或无权读取",
                    Map.of("portfolioId", id));
        }
        ListPortfolioSilosRequest.Builder listRequest = ListPortfolioSilosRequest.newBuilder()
                .setUserId(userId)
                .setPortfolioId(id);
        if (normalizedDate != null) {
            listRequest.setDate(normalizedDate);
        }
        ListPortfolioSilosResponse response;
        try {
            response = portfolioDubboService.listPortfolioSilos(listRequest.build());
        } catch (RuntimeException failure) {
            return failListSilos(failure, id, wantedSiloOrEmpty(silo), nvl(normalizedDate));
        }
        if (response.getItemsCount() == 0) {
            return fail("SNAPSHOT_DATE_NO_VALUATION", "该日期没有估值结果",
                    Map.of("portfolioId", id, "date", nvl(normalizedDate)));
        }
        String wantedSilo = silo == null ? "" : silo.trim();
        SiloMessage matched = null;
        if (!wantedSilo.isEmpty()) {
            for (SiloMessage item : response.getItemsList()) {
                if (wantedSilo.equalsIgnoreCase(item.getSilo())) {
                    matched = item;
                    break;
                }
            }
            if (matched == null) {
                return fail("SNAPSHOT_SILO_NOT_FOUND", "组合里没有这个分仓",
                        Map.of("portfolioId", id, "silo", wantedSilo));
            }
        } else if (response.getItemsCount() == 1) {
            matched = response.getItems(0);
        } else {
            return fail("SNAPSHOT_SILO_NOT_FOUND", "未指定分仓且组合有多个分仓",
                    Map.of("portfolioId", id, "available",
                            response.getItemsList().stream().map(SiloMessage::getSilo).toList()));
        }
        if (matched.getValuationDate() == null || matched.getValuationDate().isBlank()) {
            return fail("SNAPSHOT_DATE_NO_VALUATION", "该分仓在指定日期没有估值",
                    Map.of("portfolioId", id, "silo", matched.getSilo(), "date", nvl(normalizedDate)));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("portfolio_id", matched.getPortfolioId());
        data.put("silo", matched.getSilo());
        data.put("currency", matched.getCurrency());
        data.put("cash_balance", matched.getCashBalance());
        data.put("market_value", matched.getMarketValue());
        data.put("net_value", matched.getNetValue());
        data.put("valuation_date", matched.getValuationDate());
        data.put("as_of_date", matched.getValuationDate());
        List<Map<String, Object>> positions = new ArrayList<>();
        for (ValuationPositionMessage position : matched.getPositionsList()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts_code", position.getSymbol());
            row.put("symbol_type", position.getSymbolType());
            row.put("quantity", position.getQuantity());
            row.put("price", position.getLastPrice());
            row.put("market_value", position.getMarketValue());
            row.put("currency", position.getCurrency());
            positions.add(row);
        }
        data.put("positions", positions);
        return ok(data);
    }

    static String normalizeDate(String date) {
        if (date == null || date.isBlank()) {
            return null;
        }
        String trimmed = date.trim();
        try {
            if (trimmed.length() == 8 && trimmed.chars().allMatch(Character::isDigit)) {
                return LocalDate.parse(trimmed, COMPACT).format(ISO);
            }
            return LocalDate.parse(trimmed, ISO).format(ISO);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("date 必须是 YYYYMMDD 或 YYYY-MM-DD");
        }
    }

    private static Long parsePortfolioId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long id = Long.parseLong(raw.trim());
            return id > 0 ? id : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String ok(Map<String, Object> data) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("tool", TOOL);
        payload.put("data", data);
        payload.put("error", null);
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception failure) {
            return fail("SNAPSHOT_PORTFOLIO_NOT_FOUND", "结果无法序列化", Map.of());
        }
    }

    private String failGetPortfolio(RuntimeException failure, Long portfolioId, String silo, String asOfDate) {
        String[] payload = PortfolioRpcMarkers.parseBizPayload(failure.getMessage());
        if (payload != null && "404".equals(payload[0])) {
            return fail("SNAPSHOT_PORTFOLIO_NOT_FOUND", "组合不存在或无权读取",
                    Map.of("portfolioId", portfolioId));
        }
        return failDownstreamUnavailable(failure, portfolioId, silo, asOfDate);
    }

    private String failListSilos(RuntimeException failure, Long portfolioId, String silo, String asOfDate) {
        String[] payload = PortfolioRpcMarkers.parseBizPayload(failure.getMessage());
        if (payload != null && "404".equals(payload[0])) {
            return fail("SNAPSHOT_PORTFOLIO_NOT_FOUND", "组合不存在或无权读取",
                    Map.of("portfolioId", portfolioId));
        }
        if (is4xxBiz(payload)) {
            return fail("SNAPSHOT_DATE_NO_VALUATION", "该日期没有估值结果",
                    Map.of("portfolioId", portfolioId, "date", nvl(asOfDate)));
        }
        return failDownstreamUnavailable(failure, portfolioId, silo, asOfDate);
    }

    private String failDownstreamUnavailable(RuntimeException failure, Long portfolioId, String silo, String asOfDate) {
        log.warn("组合分仓快照下游不可用 portfolioId={} silo={} asOfDate={} summary={}",
                portfolioId, silo, asOfDate, exceptionSummary(failure));
        return fail("SNAPSHOT_DOWNSTREAM_UNAVAILABLE", "组合服务暂时不可用",
                Map.of("portfolioId", portfolioId, "silo", silo, "asOfDate", nvl(asOfDate)));
    }

    private static boolean is4xxBiz(String[] payload) {
        if (payload == null || payload[0] == null || payload[0].isBlank()) {
            return false;
        }
        try {
            int code = Integer.parseInt(payload[0]);
            return code >= 400 && code < 500;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static String wantedSiloOrEmpty(String silo) {
        return silo == null ? "" : silo.trim();
    }

    private static String exceptionSummary(RuntimeException failure) {
        String type = failure instanceof RpcException ? "RpcException" : failure.getClass().getSimpleName();
        String message = failure.getMessage() == null ? "" : failure.getMessage().split("\\r?\\n")[0].trim();
        if (message.length() > 200) {
            message = message.substring(0, 200);
        }
        return message.isEmpty() ? type : type + ": " + message;
    }

    private String fail(String code, String message, Map<String, Object> details) {
        return ProducerPromptTexts.failure(objectMapper, TOOL, code, message, details, Map.of(), null).text();
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}
