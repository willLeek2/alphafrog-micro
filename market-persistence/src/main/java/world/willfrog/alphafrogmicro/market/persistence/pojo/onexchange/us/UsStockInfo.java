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
 * 美股基础信息（Tiingo 语义）。
 * 本轮只定义实体，建表 SQL 与写入逻辑由需求 10 提供。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_us_stock_info",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"ts_code"})
        })
public class UsStockInfo {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    // 统一证券代码，例如 AAPL.US
    @Column(name = "ts_code", nullable = false)
    String tsCode;

    // Tiingo ticker，例如 AAPL
    @Column(name = "ticker", nullable = false)
    String ticker;

    // 证券名称
    @Column(name = "name")
    String name;

    // 交易所代码
    @Column(name = "exchange")
    String exchange;

    // 资产类型，例如 Stock
    @Column(name = "asset_type")
    String assetType;

    // 交易货币
    @Column(name = "currency")
    String currency;

    // 是否仍在交易
    @Column(name = "is_active")
    Boolean isActive;

    // 扩展字段
    @Column(name = "extended", columnDefinition = "JSONB")
    String extended;
}
