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
 * 公司行为补充表。未开通 /tiingo/corporate-actions/ 时保持空。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_us_corporate_action",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"ts_code", "action_type", "ex_date"})
        })
public class UsCorporateAction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    @Column(name = "ts_code", nullable = false)
    String tsCode;

    @Column(name = "action_type", nullable = false)
    String actionType;

    @Column(name = "amount_or_factor")
    Double amountOrFactor;

    @Column(name = "ex_date", nullable = false)
    LocalDate exDate;

    @Column(name = "declaration_date")
    LocalDate declarationDate;

    @Column(name = "record_date")
    LocalDate recordDate;

    @Column(name = "pay_date")
    LocalDate payDate;

    @Column(name = "raw_payload_json", columnDefinition = "JSONB")
    String rawPayloadJson;
}
