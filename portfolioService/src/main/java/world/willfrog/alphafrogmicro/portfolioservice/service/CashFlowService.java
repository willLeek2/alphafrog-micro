package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowResponse;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.CashTimeline;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public interface CashFlowService {

    public static final String SOURCE_DEPOSIT = "DEPOSIT";
    public static final String SOURCE_TRADE = "TRADE";
    public static final String SOURCE_DISCIPLINE_RULE = "DISCIPLINE_RULE";
    public static final String DIRECTION_IN = "CASH_IN";
    public static final String DIRECTION_OUT = "CASH_OUT";
    /** 自动补记的入金在备注和 payload 里的标记；来源字段仍是 DEPOSIT，不加新的来源取值。 */
    public static final String NOTE_AUTO_SUPPLEMENT = "自动补记";
    public static final String PAYLOAD_AUTO_SUPPLEMENT = "{\"autoSupplement\":true}";

    /** 新增资金：只收入金，必须指定分仓。 */
    CashFlowResponse createDeposit(Long portfolioId, String userId, CashFlowCreateRequest request);

    /** 某分仓截至 asOf 的分币种现金余额。 */
    List<ValuationMath.CashAmount> cashAmounts(Long portfolioId, String userId, Long siloId, LocalDate asOf);

    /** 某分仓的现金流水，按业务日期、编号排序；excludeTradeId 不为空时排除那笔交易对应的现金流水。 */
    List<PortfolioCashFlowPo> timeline(Long portfolioId, String userId, Long siloId, Long excludeTradeId);

    /** 把已有现金流水换算成时间轴上的效果。 */
    List<CashTimeline.Effect> effectsOf(List<PortfolioCashFlowPo> flows);

    /** 把一条现金流水换算成时间轴上的效果（已有流水按编号排序）。 */
    CashTimeline.Effect effectOf(PortfolioCashFlowPo flow);

    /** 一笔成交对现金的效果：买入为负、卖出为正，金额 = 数量 × 成交价。 */
    CashTimeline.Effect tradeEffect(PortfolioTradePo trade, long orderKey, Integer row);

    /**
     * 写入前的现金检查：已有流水加上本次成交按顺序累计，任何位置出现负数就抛 400 并说明还差多少。
     * 删除、纪律分仓的修改和规则写入都用这一处，保证这些入口的现金要求一致。
     */
    void ensureCashNeverNegative(List<PortfolioCashFlowPo> existing, List<CashTimeline.Effect> proposed);

    /**
     * 手动分仓写入前的自动补记方案：已有流水加上本次成交按顺序累计，哪笔本次买入让现金为负，
     * 就为它补一笔入金把余额补到 0 再继续累计。已有流水本身已经为负时 unfixable 非空，调用方照旧拒绝。
     */
    CashTimeline.AutoDepositPlan planAutoDeposits(List<PortfolioCashFlowPo> existing, List<CashTimeline.Effect> proposed);

    /** 为一笔成交写一条现金流水，source 区分手工买卖与规则买卖。 */
    PortfolioCashFlowPo recordTradeCashFlow(PortfolioTradePo trade, String source, String payloadJson);

    /**
     * 为一笔成交自动补记入金：金额是现金缺口，日期、币种、分仓跟随这笔成交，trade_id 挂在它上面，
     * 修改或删除成交时和成交自己的流水一起删除、重新计算。来源仍是 DEPOSIT，靠备注和 payload 标记与手工入金区分。
     */
    PortfolioCashFlowPo recordAutoDeposit(PortfolioTradePo trade, BigDecimal amount);

    void deleteTradeCashFlow(Long portfolioId, Long tradeId);
}
