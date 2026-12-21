package world.willfrog.alphafrogmicro.market.persistence.pojo.rag;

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

/**
 * Tiingo 英文财经新闻。tickers_json / tags_json 入库前转大写。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_us_market_news",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"tiingo_id"})
        })
public class UsMarketNews {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    @Column(name = "tiingo_id", nullable = false)
    Long tiingoId;

    @Column(name = "title", columnDefinition = "TEXT")
    String title;

    @Column(name = "url", columnDefinition = "TEXT")
    String url;

    @Column(name = "description", columnDefinition = "TEXT")
    String description;

    @Column(name = "source")
    String source;

    @Column(name = "tickers_json", columnDefinition = "JSONB")
    String tickersJson;

    @Column(name = "tags_json", columnDefinition = "JSONB")
    String tagsJson;

    @Column(name = "published_date")
    Instant publishedDate;

    @Column(name = "crawl_date")
    Instant crawlDate;

    @Column(name = "created_at")
    Instant createdAt;
}
