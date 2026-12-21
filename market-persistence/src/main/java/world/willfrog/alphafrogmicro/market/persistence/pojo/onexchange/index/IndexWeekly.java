package world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.quote.Quote;

@Entity
@Getter
@Setter
@NoArgsConstructor
@Table( name = "alphafrog_index_weekly",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"ts_code", "trade_date"})
        } )
public class IndexWeekly extends Quote {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long indexWeeklyId;
}
