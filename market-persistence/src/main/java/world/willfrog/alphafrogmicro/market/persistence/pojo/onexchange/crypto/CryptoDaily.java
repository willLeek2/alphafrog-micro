package world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.crypto;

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

/**
 * 主流加密货币日线。成交量允许小数；trade_count 映射 tradesDone。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_crypto_daily",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"ts_code", "trade_date"})
        })
public class CryptoDaily {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    @Column(name = "ts_code", nullable = false)
    String tsCode;

    @Column(name = "ticker", nullable = false)
    String ticker;

    @Column(name = "base_currency")
    String baseCurrency;

    @Column(name = "quote_currency")
    String quoteCurrency;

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
    Double volume;

    @Column(name = "volume_notional")
    Double volumeNotional;

    @Column(name = "trade_count")
    Long tradeCount;

    @Column(name = "created_at")
    Instant createdAt;

    @Column(name = "updated_at")
    Instant updatedAt;
}
