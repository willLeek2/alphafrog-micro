package world.willfrog.alphafrogmicro.asset.onexchange.query;

import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfAdjFactor;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;

import java.util.List;

/**
 * ETF 查询的领域服务接口：只返回数据库实体，不出现任何 proto 类型。
 *
 * 新的 OnExchangeAssetCoreService 与旧的 DomesticListedAssetService 兼容实现都调用这里，
 * ETF 的检索与查询逻辑只写一份。
 */
public interface EtfQueryService {

    /** 按 ETF 代码精确查询；没有命中返回 null */
    EtfInfo findEtfInfoByTsCode(String tsCode);

    /**
     * 关键词检索：MeiliSearch 优先，引擎调用异常时回退数据库关键字模糊查询。
     * 引擎正常返回（包括零条）时以引擎结果为准，不再查库。
     */
    List<EtfInfo> searchEtfs(String keyword, int limit);

    /** 按跟踪的指数代码查询 ETF（旧实现的关键词检索补查分支使用） */
    List<EtfInfo> searchEtfsByIndexCode(String indexCode, int limit);

    /** 按代码与日期范围查询 ETF 日线；数据库里可空行情列在实体里保持 null */
    List<EtfDaily> getEtfDailyByTsCodeAndDateRange(String tsCode, long startDate, long endDate);

    /** 按代码与日期范围查询 ETF 复权因子 */
    List<EtfAdjFactor> getEtfAdjFactorsByTsCodeAndDateRange(String tsCode, long startDate, long endDate);

    /** 按代码与日期范围查询 ETF 份额规模 */
    List<EtfShareSize> getEtfShareSizesByTsCodeAndDateRange(String tsCode, long startDate, long endDate);
}
