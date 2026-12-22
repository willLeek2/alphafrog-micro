package world.willfrog.agent.platform.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 模型单价版本行，对应表 {@code alphafrog_agent_model_price}。
 *
 * <p>一版一行，按 {@code (modelName, effectiveFrom)} 追加。本版按模型名定价，
 * {@code endpointName} 先留空。历史行不允许修改或删除。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentModelPrice {

    public static final String UNIT_PER_MILLION_TOKENS = "PER_MILLION_TOKENS";
    public static final String CURRENCY_USD = "USD";

    /** 主键；插入后由数据库回填。 */
    private Long id;

    /** 模型名。 */
    private String modelName;

    /** 入口名；本版按模型定价，先留空。 */
    private String endpointName;

    /** 单价版本，格式 {@code yyyyMMdd-序号}。 */
    private String priceVersion;

    /** 开始生效时间。 */
    private OffsetDateTime effectiveFrom;

    /** 输入单价（每百万词元）。 */
    private BigDecimal inputUnitPrice;

    /** 输出单价（每百万词元）。 */
    private BigDecimal outputUnitPrice;

    /** 缓存输入单价；为空时缓存部分按输入单价计算。 */
    private BigDecimal cachedInputUnitPrice;

    /** 计价单位，本版 {@code PER_MILLION_TOKENS}。 */
    private String priceUnit;

    /** 币种，默认 USD。 */
    private String currency;

    /** 入库时间。 */
    private OffsetDateTime createdAt;

    /** 写入服务入参；手工 SQL 写入时为 {@code manual-sql}。 */
    private String createdBy;
}
