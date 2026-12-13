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
 * 美国场内基金净值（Tiingo 语义）。
 * 本轮只定义实体，建表 SQL 与写入逻辑由需求 10 提供。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_us_fund_nav",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"ts_code", "nav_date"})
        })
public class UsFundNav {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    @Column(name = "ts_code", nullable = false)
    String tsCode;

    @Column(name = "nav_date", nullable = false)
    Long navDate;

    @Column(name = "unit_nav")
    Double unitNav;
}
