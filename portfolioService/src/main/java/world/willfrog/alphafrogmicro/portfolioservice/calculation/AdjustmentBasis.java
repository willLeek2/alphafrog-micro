package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 字段的复权方式。本版取值：
 * {@link #NONE} 非价格（含复权因子本身）；
 * {@link #RAW} 未复权价格或净值；
 * {@link #CUMULATIVE_ADJUSTED} 按交易日累计因子构造的价格；
 * {@link #SOURCE_CUMULATIVE} 数据来源直接给出的累计复权净值，只给 {@code adj_nav}。
 */
public enum AdjustmentBasis {
    NONE,
    RAW,
    CUMULATIVE_ADJUSTED,
    SOURCE_CUMULATIVE
}
