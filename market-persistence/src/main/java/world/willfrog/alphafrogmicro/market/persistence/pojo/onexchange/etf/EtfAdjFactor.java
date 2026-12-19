package world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Getter
@Setter
@NoArgsConstructor
@Table(name = "alphafrog_domestic_etf_adj_factor",
        uniqueConstraints = @UniqueConstraint(columnNames = {"ts_code", "trade_date"}))
public class EtfAdjFactor {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "ts_code", nullable = false)
    private String tsCode;

    @Column(name = "trade_date", nullable = false)
    private Long tradeDate;

    @Column(name = "adj_factor", nullable = false)
    private Double adjFactor;

    @Column(name = "written_at")
    private LocalDateTime writtenAt;

    @Column(name = "data_revision")
    private Long dataRevision;

    @Column(name = "created_at")
    private LocalDateTime createdAt;
}
