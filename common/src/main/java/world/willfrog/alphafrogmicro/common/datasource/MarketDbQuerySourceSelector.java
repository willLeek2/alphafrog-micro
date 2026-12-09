package world.willfrog.alphafrogmicro.common.datasource;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * 行情库查询的连接选择：开关打开时使用独立只读连接池，关闭时回落 agent 主库。
 *
 * <p>选择逻辑原先长在工具类里（各自注入两个数据源再分叉），下沉到这里后，
 * 消费方只面对一个入口：{@link #activeSource()} 返回本次查询应使用的数据源
 * 与它是否为专用只读连接。两个数据源都允许缺席（例如单测环境），缺席时
 * {@link #available()} 返回 false，调用方据此给出自己的失败语义。</p>
 */
public final class MarketDbQuerySourceSelector {

    /** 本次查询应使用的数据源与连接性质。 */
    public record ActiveSource(DataSource dataSource, boolean dedicatedReadOnly) {}

    private final DataSource mainSource;
    private final DataSource marketReadSource;
    private final boolean marketReadEnabled;

    public MarketDbQuerySourceSelector(DataSource mainSource,
                                       DataSource marketReadSource,
                                       boolean marketReadEnabled) {
        this.mainSource = mainSource;
        this.marketReadSource = marketReadSource;
        this.marketReadEnabled = marketReadEnabled;
    }

    /** 两类连接是否至少有一类装配可用。 */
    public boolean available() {
        return activeSourceOrNull() != null;
    }

    /**
     * 返回本次查询应使用的数据源。
     *
     * @throws IllegalStateException 开关打开但专用连接没有装配，或两类连接都不存在
     */
    public ActiveSource activeSource() {
        ActiveSource source = activeSourceOrNull();
        if (source == null) {
            throw new IllegalStateException("market db query source is not wired");
        }
        return source;
    }

    private ActiveSource activeSourceOrNull() {
        if (marketReadEnabled) {
            if (marketReadSource == null) {
                throw new IllegalStateException(
                        "alphafrog.market-read.enabled=true but marketReadDataSource is missing");
            }
            return new ActiveSource(marketReadSource, true);
        }
        return mainSource == null ? null : new ActiveSource(mainSource, false);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof MarketDbQuerySourceSelector that
                && Objects.equals(mainSource, that.mainSource)
                && Objects.equals(marketReadSource, that.marketReadSource)
                && marketReadEnabled == that.marketReadEnabled;
    }

    @Override
    public int hashCode() {
        return Objects.hash(mainSource, marketReadSource, marketReadEnabled);
    }
}
