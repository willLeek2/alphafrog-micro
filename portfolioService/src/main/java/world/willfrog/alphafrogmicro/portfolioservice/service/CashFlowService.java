package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowResponse;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.CashTimeline;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;

import java.time.LocalDate;
import java.util.List;

public interface CashFlowService {

    public static final String SOURCE_DEPOSIT = "DEPOSIT";
    public static final String SOURCE_TRADE = "TRADE";
    public static final String SOURCE_DISCIPLINE_RULE = "DISCIPLINE_RULE";
    public static final String DIRECTION_IN = "CASH_IN";
    public static final String DIRECTION_OUT = "CASH_OUT";

    /** 新增资金：只收入金，必须指定分仓。 */
    CashFlowResponse createDeposit(Long portfolioId, String userId, CashFlowCreateRequest request);

    /** 某分仓截至 asOf 的分币种现金余额。 */
    List<ValuationMath.CashAmount> cashAmounts(Long portfolioId, String userId, Long siloId, LocalDate asOf);

    /** 某分仓的现金流水，按业务日期、编号排序；excludeTradeId 不为空时排除那笔交易对应的现金流水。 */
    List<PortfolioCashFlowPo> timeline(Long portfolioId, String userId, Long siloId, Long excludeTradeId);

    /** 把已有现金流水换算成时间轴上的效果。 */
    List<CashTimeline.Effect> effectsOf(List<PortfolioCashFlowPo> flows);

    /** 一笔成交对现金的效果：买入为负、卖出为正，金额 = 数量 × 成交价。 */
    CashTimeline.Effect tradeEffect(PortfolioTradePo trade, long orderKey, Integer row);

    /**
     * 写入前的现金检查：已有流水加上本次成交按顺序累计，任何位置出现负数就抛 400 并说明还差多少。
     * 单笔录入、批量录入、修改、删除和规则写入都用这一处，保证各入口的现金要求一致。
     */
    void ensureCashNeverNegative(List<PortfolioCashFlowPo> existing, List<CashTimeline.Effect> proposed);

    /** 为一笔成交写一条现金流水，source 区分手工买卖与规则买卖。 */
    PortfolioCashFlowPo recordTradeCashFlow(PortfolioTradePo trade, String source, String payloadJson);

    void deleteTradeCashFlow(Long portfolioId, Long tradeId);
}
