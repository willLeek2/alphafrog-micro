package world.willfrog.alphafrogmicro.common.datasource;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * 行情库查询的连接选择：开关打开且专用只读连接已装配时使用该连接。
 *
 * <p>开关关闭，或开关打开但专用连接缺席时，{@link #available()} 返回 false。
 * 这两种情况都返回不可用，不改用 agent 主库。消费方只面对一个入口：
 * {@link #activeSource()} 返回本次查询应使用的专用只读数据源。
 * 构造参数里的主库引用只用于兼容既有装配，选择逻辑不再使用它。</p>
 */
public final class MarketDbQuerySourceSelector {

    /** 本次查询应使用的数据源与连接性质。 */
    public record ActiveSource(DataSource dataSource, boolean dedicatedReadOnly) {}

    /** 这个主库参数是为了兼容旧的构造方式保留下来的，选择逻辑不再回落到主库。 */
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

    /** 开关打开且专用只读连接已装配时为 true；关闭或专用连接缺席时为 false，不抛异常。 */
    public boolean available() {
        return marketReadEnabled && marketReadSource != null;
    }

    /**
     * 返回本次查询应使用的专用只读数据源。
     *
     * @throws IllegalStateException 开关关闭（拒绝回落到 agent 主库），或开关打开但专用连接没有装配
     */
    public ActiveSource activeSource() {
        if (!marketReadEnabled) {
            throw new IllegalStateException("行情只读库未启用，拒绝回落到 agent 主库");
        }
        if (marketReadSource == null) {
            throw new IllegalStateException("market db query source is not wired");
        }
        return new ActiveSource(marketReadSource, true);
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
