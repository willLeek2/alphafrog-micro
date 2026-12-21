package world.willfrog.alphafrogmicro.asset.onexchange.query;

import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.CbDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StkAh;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockBalancesheet;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockCashflow;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockExpress;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockFinaIndicator;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockIncome;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockReportRc;

import java.util.List;

/**
 * 股票查询的领域服务接口：只返回数据库实体，不出现任何 proto 类型。
 *
 * 新的 OnExchangeAssetCoreService / OnExchangeStockExtraService 与旧的
 * DomesticStockService 兼容实现都调用这里，业务逻辑只写一份。
 *
 * 除了下面这些「跨实现共享」的方法，实现类可以按自己需要继续扩展方法；
 * 但不要修改或删除已有方法签名，其他实现依赖它们。
 */
public interface StockQueryService {

    /** 按股票代码精确查询（大小写不敏感），最多返回 10 条；没有命中返回空列表 */
    List<StockInfo> findStockInfoByTsCode(String tsCode);

    /**
     * 同一代码下大于 0 的最早退市日；没有正值时返回 null。
     * 查询结果用这个值填 optional 退市日，空、-1、0 都不设置该字段。
     */
    Long getEarliestPositiveDelistDate(String tsCode);

    /** 按名称模糊查询（数据库 LIKE），作为 MeiliSearch 关闭或异常时的兜底 */
    List<StockInfo> searchStockInfoByName(String keyword, int limit);

    /**
     * 只用于用户检索的按代码片段模糊命中（数据库 LIKE），例如裸数字代码 000001 命中 000001.SZ。
     * 详情/标识查询仍走 {@link #findStockInfoByTsCode(String)}，不要用本方法做精确等值判断。
     */
    List<StockInfo> searchStockInfoByTsCodeLike(String keyword, int limit);

    /**
     * 旧 searchStock 的完整语义：MeiliSearch 优先，引擎调用异常时回退数据库按名称模糊查询。
     * 引擎正常返回零条时也以引擎结果为准，不再查库。
     *
     * @param limit 同时用于 MeiliSearch 与数据库兜底的条数
     */
    List<StockInfo> searchStocks(String keyword, int limit);

    /**
     * 与 {@link #searchStocks(String, int)} 相同，但 MeiliSearch 与数据库兜底可以用不同条数。
     * 旧实现里 searchStock 的引擎上限是 20、数据库兜底上限是 10，
     * searchStockES 两者都是 20；兼容实现要保持这两个旧语义不变。
     */
    List<StockInfo> searchStocks(String keyword, int meiliLimit, int dbLimit);

    /** 按代码与日期范围查询股票日线；数据库里可空行情列在实体里保持 null */
    List<StockDaily> getStockDailyByTsCodeAndDateRange(String tsCode, long startDate, long endDate);

    /** 按交易日查询全部股票日线 */
    List<StockDaily> getStockDailyByTradeDate(long tradeDate);

    /** 按偏移与条数取股票代码列表（旧 getStockTsCode 契约） */
    List<String> listStockTsCodes(int offset, int limit);

    /** 按代码与交易日窗口查询可转债日线 */
    List<CbDaily> getCbDailyByTsCodeAndDateRange(String tsCode, long startDate, long endDate);

    /** 按代码与交易日窗口查询 AH 比价 */
    List<StkAh> getStkAhByTsCodeAndDateRange(String tsCode, long startDate, long endDate);

    /** 按代码与报告期窗口查询利润表 */
    List<StockIncome> queryStockIncome(String tsCode, long startDate, long endDate);

    /** 按代码与报告期窗口查询资产负债表 */
    List<StockBalancesheet> queryStockBalancesheet(String tsCode, long startDate, long endDate);

    /** 按代码与报告期窗口查询现金流量表 */
    List<StockCashflow> queryStockCashflow(String tsCode, long startDate, long endDate);

    /** 按代码与报告期窗口查询业绩快报 */
    List<StockExpress> queryStockExpress(String tsCode, long startDate, long endDate);

    /** 按代码与报告期窗口查询财务指标 */
    List<StockFinaIndicator> queryStockFinaIndicator(String tsCode, long startDate, long endDate);

    /** 按代码与报告日期窗口查询券商盈利预测 */
    List<StockReportRc> queryStockReportRc(String tsCode, long startDate, long endDate);
}
