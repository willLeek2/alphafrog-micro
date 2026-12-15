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

import java.time.LocalDate;

/**
 * 美股主板股票与场内 ETF 基础资料。asset_type 只允许 Stock / ETF。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_us_stock_info",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"ts_code"}),
                @UniqueConstraint(columnNames = {"ticker"})
        })
public class UsStockInfo {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    @Column(name = "ts_code", nullable = false)
    String tsCode;

    @Column(name = "ticker", nullable = false)
    String ticker;

    @Column(name = "perma_ticker")
    String permaTicker;

    @Column(name = "open_figi")
    String openFigi;

    @Column(name = "name")
    String name;

    @Column(name = "exchange_code")
    String exchangeCode;

    @Column(name = "asset_type")
    String assetType;

    @Column(name = "price_currency")
    String priceCurrency;

    @Column(name = "description", columnDefinition = "TEXT")
    String description;

    @Column(name = "start_date")
    LocalDate startDate;

    @Column(name = "end_date")
    LocalDate endDate;

    @Column(name = "is_active")
    Boolean isActive;
}
