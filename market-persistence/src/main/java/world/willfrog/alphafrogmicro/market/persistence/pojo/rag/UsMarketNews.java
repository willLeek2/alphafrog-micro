package world.willfrog.alphafrogmicro.market.persistence.pojo.rag;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 美股市场新闻（Tiingo 语义）。
 * 本轮只定义实体，建表 SQL 与写入逻辑由需求 10 提供。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "alphafrog_us_market_news")
public class UsMarketNews {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    Long id;

    // 关联的统一证券代码，可为空（市场级新闻）
    @Column(name = "ts_code")
    String tsCode;

    @Column(name = "title")
    String title;

    @Column(name = "url", length = 1000)
    String url;

    @Column(name = "source")
    String source;

    // 发布时间戳
    @Column(name = "published_at")
    Long publishedAt;

    @Column(name = "summary", columnDefinition = "TEXT")
    String summary;

    // 扩展字段
    @Column(name = "extended", columnDefinition = "JSONB")
    String extended;
}
