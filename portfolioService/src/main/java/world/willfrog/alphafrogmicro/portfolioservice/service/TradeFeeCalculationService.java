package world.willfrog.alphafrogmicro.portfolioservice.service;

import java.math.BigDecimal;

/**
 * 计算一笔成交应计的费用。默认实现与规则分仓回测辅助库同一套语义：
 * 滑点、印花税、场外申赎费用为 0；股票或场内基金且佣金比例为正时按成交额乘比例，四舍五入到分。
 * 手动分仓账本不调用本接口。
 */
public interface TradeFeeCalculationService {

    /**
     * @param side 买卖方向，只接受 BUY 或 SELL
     * @param instrumentKind 品种，例如 stock、etf、fund；滑点、印花税、场外申赎相关取值费用为 0
     * @param quantity 成交数量，必须为正
     * @param price 成交价格，必须为正
     * @param listedCommissionRate 场内佣金比例，可空；未填或非正时场内佣金为 0
     * @return 应计费用，单位元，两位小数
     */
    BigDecimal calculate(String side,
                         String instrumentKind,
                         BigDecimal quantity,
                         BigDecimal price,
                         BigDecimal listedCommissionRate);
}
