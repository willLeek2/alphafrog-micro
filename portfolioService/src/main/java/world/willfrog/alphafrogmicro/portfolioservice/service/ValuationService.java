package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;

import java.time.LocalDate;

public interface ValuationService {

    /**
     * 估值。silo 为空时两个分仓分别重放再相加（持仓明细每条带 silo，顶层 silo 为空）；
     * 指定分仓时只估该分仓。totalValue 仍只表示持仓市值，cashBalance 是现金，netValue = 持仓市值 + 现金。
     */
    ValuationResponse valuate(Long portfolioId, String userId, String dateText, String silo);

    /** 一个分仓在某一天的快照，按分仓重放持仓、取行情价、累计现金。 */
    SiloSnapshot snapshotOf(PortfolioPo portfolio, String userId, PortfolioSiloPo silo, LocalDate valuationDate);

    /** 不传日期按北京时间今天；传了按 yyyy-MM-dd 解析，格式错误返回 400。 */
    LocalDate resolveDate(String dateText);
}
