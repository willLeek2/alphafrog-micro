package world.willfrog.alphafrogmicro.market.persistence.pojo.tiingo;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Tiingo 采集游标。键如 daily:{ts_code}、nav:{ts_code}、news:crawlDate、meta:{ts_code}。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_tiingo_fetch_cursor")
public class TiingoFetchCursor {

    @Id
    @Column(name = "cursor_key")
    String cursorKey;

    @Column(name = "cursor_value")
    String cursorValue;

    @Column(name = "updated_at")
    Instant updatedAt;
}
