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

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 美股股票与 ETF 日线：未复权四价、CRSP 复权四价、分红与拆股因子。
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
    LocalDate tradeDate;

    @Column(name = "open")
    Double open;

    @Column(name = "high")
    Double high;

    @Column(name = "low")
    Double low;

    @Column(name = "close")
    Double close;

    @Column(name = "volume")
    Long volume;

    @Column(name = "adj_open")
    Double adjOpen;

    @Column(name = "adj_high")
    Double adjHigh;

    @Column(name = "adj_low")
    Double adjLow;

    @Column(name = "adj_close")
    Double adjClose;

    @Column(name = "adj_volume")
    Long adjVolume;

    @Column(name = "div_cash")
    Double divCash;

    @Column(name = "split_factor")
    Double splitFactor;

    @Column(name = "created_at")
    Instant createdAt;

    @Column(name = "updated_at")
    Instant updatedAt;

    @Column(name = "written_at")
    LocalDateTime writtenAt;

    @Column(name = "data_revision")
    Integer dataRevision;
}
