package world.willfrog.alphafrogmicro.portfolioservice.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;

@Data
@Builder
public class AssetDayQuoteResponse {
    @JsonProperty("isTradingDay")
    private boolean tradingDay;
    @JsonProperty("calendarRecordFound")
    private boolean calendarRecordFound;
    private String nearestTradingDate;
    @JsonProperty("hasValidQuote")
    private boolean hasValidQuote;
    private BigDecimal open;
    private BigDecimal high;
    private BigDecimal low;
    private BigDecimal close;
    private BigDecimal unitNav;
    private String currency;
    private String reasonCode;
    private String message;
}
