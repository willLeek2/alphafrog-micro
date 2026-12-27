package world.willfrog.alphafrogmicro.portfolioservice.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.experimental.UtilityClass;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PortfolioResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeAutoDeposit;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;

import java.util.Collections;
import java.util.List;

@UtilityClass
public class PortfolioConverter {
    private static final Logger log = LoggerFactory.getLogger(PortfolioConverter.class);
    private static final TypeReference<List<String>> LIST_STRING = new TypeReference<>() {};

    public static PortfolioResponse toResponse(PortfolioPo po, ObjectMapper objectMapper) {
        List<String> tags = parseTags(po.getTagsJson(), objectMapper);
        return PortfolioResponse.builder()
                .id(po.getId())
                .userId(po.getUserId())
                .name(po.getName())
                .visibility(po.getVisibility())
                .tags(tags)
                .portfolioType(po.getPortfolioType())
                .baseCurrency(po.getBaseCurrency())
                .benchmarkSymbol(po.getBenchmarkSymbol())
                .status(po.getStatus())
                .timezone(po.getTimezone())
                .createdAt(po.getCreatedAt())
                .updatedAt(po.getUpdatedAt())
                .build();
    }

    public static String toTagsJson(List<String> tags, ObjectMapper objectMapper) {
        try {
            if (tags == null) {
                return "[]";
            }
            return objectMapper.writeValueAsString(tags);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize tags, fallback to empty array", e);
            return "[]";
        }
    }

    /** 交易流水转对外响应；silo 是所属分仓的取值（MANUAL / DISCIPLINE），由调用方按分仓主键换算。 */
    public static TradeResponse toTradeResponse(PortfolioTradePo po, String silo) {
        return toTradeResponse(po, silo, null);
    }

    /** 同上，并带上这次入账自动补记的入金；没有补记时 autoDeposit 传 null。 */
    public static TradeResponse toTradeResponse(PortfolioTradePo po, String silo, PortfolioCashFlowPo autoDeposit) {
        return TradeResponse.builder()
                .id(po.getId())
                .portfolioId(po.getPortfolioId())
                .symbol(po.getSymbol())
                .symbolType(po.getSymbolType())
                .currency(po.getCurrency())
                .eventType(po.getEventType())
                .quantity(po.getQuantity())
                .price(po.getPrice())
                .fee(po.getFee())
                .slippage(po.getSlippage())
                .tradeDate(po.getTradeDate())
                .tradeTime(po.getTradeTime())
                .settleDate(po.getSettleDate())
                .note(po.getNote())
                .silo(silo)
                .autoDeposit(autoDeposit == null ? null : TradeAutoDeposit.builder()
                        .amount(autoDeposit.getAmount())
                        .currency(autoDeposit.getCurrency())
                        .flowId(autoDeposit.getId())
                        .build())
                .build();
    }

    /** 持仓转对外响应；silo 是所属分仓的取值。 */
    public static HoldingResponse toHoldingResponse(PortfolioHoldingPo po, String silo) {
        return HoldingResponse.builder()
                .id(po.getId())
                .portfolioId(po.getPortfolioId())
                .symbol(po.getSymbol())
                .symbolType(po.getSymbolType())
                .currency(po.getCurrency())
                .exchange(po.getExchange())
                .positionSide(po.getPositionSide())
                .quantity(po.getQuantity())
                .avgCost(po.getAvgCost())
                .updatedAt(po.getUpdatedAt())
                .silo(silo)
                .build();
    }

    private static List<String> parseTags(String json, ObjectMapper objectMapper) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, LIST_STRING);
        } catch (Exception e) {
            log.warn("Failed to parse tags json: {}", json, e);
            return Collections.emptyList();
        }
    }
}
