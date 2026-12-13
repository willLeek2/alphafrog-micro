package world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 美股日线行情（Tiingo 语义）。
 * 本轮只定义实体，建表 SQL 与写入逻辑由需求 10 提供。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_us_stock_daily",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"ts_code", "trade_date"})
        })
public class UsStockDaily {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    @Column(name = "ts_code", nullable = false)
    String tsCode;

    @Column(name = "trade_date", nullable = false)
    Long tradeDate;

    @Column(name = "open")
    Double open;

    @Column(name = "high")
    Double high;

    @Column(name = "low")
    Double low;

    @Column(name = "close")
    Double close;

    @Column(name = "volume")
    Double volume;

    @Column(name = "adj_open")
    Double adjOpen;

    @Column(name = "adj_high")
    Double adjHigh;

    @Column(name = "adj_low")
    Double adjLow;

    @Column(name = "adj_close")
    Double adjClose;

    @Column(name = "adj_volume")
    Double adjVolume;

    @Column(name = "div_cash")
    Double divCash;

    @Column(name = "split_factor")
    Double splitFactor;
}
