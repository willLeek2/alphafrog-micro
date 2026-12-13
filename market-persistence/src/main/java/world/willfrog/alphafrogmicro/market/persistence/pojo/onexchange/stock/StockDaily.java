package world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock;

import jakarta.persistence.Column;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.quote.Quote;



@Getter
@Setter
@NoArgsConstructor
public class StockDaily extends Quote {
    @Column(name = "id")
    Long stockDailyId;

    @Column(name = "adj_factor")
    Double adjFactor;

    @Column(name = "valuation", columnDefinition = "JSONB")
    String valuation;

    @Column(name = "share_turnover", columnDefinition = "JSONB")
    String shareTurnover;

    @Override
    public String toString() {
        return "StockDaily{" +
                "stockDailyId=" + stockDailyId +
                ", tsCode='" + tsCode + '\'' +
                ", tradeDate=" + tradeDate +
                ", close=" + close +
                ", open=" + open +
                ", high=" + high +
                ", low=" + low +
                ", preClose=" + preClose +
                ", change=" + change +
                ", pctChg=" + pctChg +
                ", vol=" + vol +
                ", amount=" + amount +
                '}';
    }

}
