package world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund;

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
 * 美国场内基金基础信息（Tiingo 语义）。
 * 本轮只定义实体，建表 SQL 与写入逻辑由需求 10 提供。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_us_fund_info",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"ts_code"})
        })
public class UsFundInfo {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    @Column(name = "ts_code", nullable = false)
    String tsCode;

    @Column(name = "name")
    String name;

    @Column(name = "fund_type")
    String fundType;

    @Column(name = "currency")
    String currency;

    @Column(name = "exchange")
    String exchange;

    @Column(name = "is_active")
    Boolean isActive;

    @Column(name = "extended", columnDefinition = "JSONB")
    String extended;
}
