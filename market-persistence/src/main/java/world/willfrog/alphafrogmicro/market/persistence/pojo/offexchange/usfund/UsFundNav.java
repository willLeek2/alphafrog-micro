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

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 美国场外共同基金每日净值。unit_nav 映射日终 close，adj_nav 映射 adjClose。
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
    LocalDate navDate;

    @Column(name = "unit_nav")
    Double unitNav;

    @Column(name = "adj_nav")
    Double adjNav;

    @Column(name = "div_cash")
    Double divCash;

    @Column(name = "split_factor")
    Double splitFactor;

    @Column(name = "volume")
    Long volume;

    @Column(name = "created_at")
    Instant createdAt;

    @Column(name = "updated_at")
    Instant updatedAt;

    @Column(name = "written_at")
    LocalDateTime writtenAt;

    @Column(name = "data_revision")
    Integer dataRevision;
}
