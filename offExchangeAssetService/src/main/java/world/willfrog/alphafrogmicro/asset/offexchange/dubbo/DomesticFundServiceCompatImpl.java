package world.willfrog.alphafrogmicro.asset.offexchange.dubbo;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.offexchange.query.FundQueryService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticEtfShareSizeItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticEtfShareSizesByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticEtfShareSizesByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundInfoByTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundInfoByTsCodeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundInfoFullItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundInfoSimpleItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundNavItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundNavsByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundNavsByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioBySymbolAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioBySymbolAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundSearchResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DubboDomesticFundServiceTriple.DomesticFundServiceImplBase;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundPortfolio;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.LongConsumer;

/**
 * 旧契约 DomesticFundService 的兼容实现（6 个只读 RPC）。
 *
 * 第一阶段新旧接口同时发布：调用方还没切到新契约时，旧 RPC 仍然可用。
 * 这里只做「旧 proto 请求 → {@link FundQueryService} → 旧 proto 响应」的映射，
 * 业务逻辑与旧 {@code DomesticFundServiceImpl} 一致（limit、字段映射、空结果告警、
 * 异常时返回空响应且不向调用方抛）。DAO 换成 market-persistence 的 DAO，
 * ETF 份额实体换成 {@code pojo.onexchange.etf.EtfShareSize}。
 *
 * 唯一的刻意差异：旧实现里 annDate / unitNav / adjNav / endDate / mkv / amount 等
 * 非 optional proto 字段直接拆箱，数据库空值会抛空指针并把整个响应吞成空；
 * 这里按需求 09 缺陷 2 的要求逐字段判空，空值跳过并以 proto 默认值 0 返回，
 * 同一区间里其它行仍会正常返回。
 */
@DubboService
@Service
@Slf4j
public class DomesticFundServiceCompatImpl
        extends DomesticFundServiceImplBase {

    /** 旧 searchDomesticFundInfo 固定取 100 条（由领域服务的 MeiliSearch 上限保证） */
    private static final int SEARCH_LIMIT = 100;

    private final FundQueryService fundQueryService;

    public DomesticFundServiceCompatImpl(FundQueryService fundQueryService) {
        this.fundQueryService = fundQueryService;
    }

    @Override
    public DomesticFundInfoByTsCodeResponse getDomesticFundInfoByTsCode(
            DomesticFundInfoByTsCodeRequest request) {
        String tsCode = request.getTsCode();
        try {
            List<FundInfo> fundInfoList = fundQueryService.findFundInfoByTsCode(tsCode);
            DomesticFundInfoByTsCodeResponse.Builder responseBuilder =
                    DomesticFundInfoByTsCodeResponse.newBuilder();
            for (FundInfo fundInfo : fundInfoList) {
                if (fundInfo == null) {
                    continue;
                }
                log.debug("FundInfo: {}", fundInfo);
                DomesticFundInfoFullItem.Builder itemBuilder = DomesticFundInfoFullItem.newBuilder()
                        .setTsCode(nullToEmpty(fundInfo.getTsCode()))
                        .setName(nullToEmpty(fundInfo.getName()));

                // 设置 optional 字段，并检查是否为 null
                setStringIfPresent(itemBuilder::setManagement, fundInfo.getManagement());
                setStringIfPresent(itemBuilder::setCustodian, fundInfo.getCustodian());
                setStringIfPresent(itemBuilder::setFundType, fundInfo.getFundType());
                setLongIfPresent(itemBuilder::setFoundDate, fundInfo.getFoundDate());
                setLongIfPresent(itemBuilder::setDueDate, fundInfo.getDueDate());
                setLongIfPresent(itemBuilder::setListDate, fundInfo.getListDate());
                setLongIfPresent(itemBuilder::setIssueDate, fundInfo.getIssueDate());
                setLongIfPresent(itemBuilder::setDelistDate, fundInfo.getDelistDate());
                setDoubleIfPresent(itemBuilder::setIssueAmount, fundInfo.getIssueAmount());
                setDoubleIfPresent(itemBuilder::setMFee, fundInfo.getMFee());
                setDoubleIfPresent(itemBuilder::setCFee, fundInfo.getCFee());
                setDoubleIfPresent(itemBuilder::setDurationYear, fundInfo.getDurationYear());
                setDoubleIfPresent(itemBuilder::setPValue, fundInfo.getPValue());
                setDoubleIfPresent(itemBuilder::setMinAmount, fundInfo.getMinAmount());
                setDoubleIfPresent(itemBuilder::setExpReturn, fundInfo.getExpReturn());
                setStringIfPresent(itemBuilder::setBenchmark, fundInfo.getBenchmark());
                setStringIfPresent(itemBuilder::setStatus, fundInfo.getStatus());
                setStringIfPresent(itemBuilder::setInvestType, fundInfo.getInvestType());
                setStringIfPresent(itemBuilder::setType, fundInfo.getType());
                setStringIfPresent(itemBuilder::setTrustee, fundInfo.getTrustee());
                setLongIfPresent(itemBuilder::setPurcStartDate, fundInfo.getPurcStartDate());
                setLongIfPresent(itemBuilder::setRedmStartDate, fundInfo.getRedmStartDate());
                setStringIfPresent(itemBuilder::setMarket, fundInfo.getMarket());

                responseBuilder.addItems(itemBuilder.build());
            }
            return responseBuilder.build();
        } catch (Exception e) {
            log.error("Error occurred while getting fund info for tsCode: {}", tsCode, e);
            // 返回空响应而不是 null，避免客户端 NPE
            return DomesticFundInfoByTsCodeResponse.newBuilder().build();
        }
    }

    @Override
    public DomesticFundNavsByTsCodeAndDateRangeResponse getDomesticFundNavsByTsCodeAndDateRange(
            DomesticFundNavsByTsCodeAndDateRangeRequest request) {
        String tsCode = request.getTsCode();
        long startDateTimestamp = request.getStartDateTimestamp();
        long endDateTimestamp = request.getEndDateTimestamp();

        List<FundNav> fundNavList;
        try {
            fundNavList = fundQueryService.getFundNavs(tsCode, startDateTimestamp, endDateTimestamp);
        } catch (Exception e) {
            log.error("Error occurred while getting fund navs for tsCode: {}, dateRange: {}-{}",
                    tsCode, startDateTimestamp, endDateTimestamp, e);
            // 返回空响应而不是 null，避免客户端 NPE
            return DomesticFundNavsByTsCodeAndDateRangeResponse.newBuilder().build();
        }

        if (fundNavList == null || fundNavList.isEmpty()) {
            log.warn("Fund nav data not found for tsCode: {}, dateRange: {}-{}",
                    tsCode, startDateTimestamp, endDateTimestamp);
            return DomesticFundNavsByTsCodeAndDateRangeResponse.newBuilder().build();
        }

        try {
            DomesticFundNavsByTsCodeAndDateRangeResponse.Builder responseBuilder =
                    DomesticFundNavsByTsCodeAndDateRangeResponse.newBuilder();
            for (FundNav fundNav : fundNavList) {
                if (fundNav == null) {
                    continue;
                }
                DomesticFundNavItem.Builder itemBuilder = DomesticFundNavItem.newBuilder()
                        .setTsCode(nullToEmpty(fundNav.getTsCode()));
                // 非 optional 字段也先判空，空值保持 proto 默认值 0，不因一行空数据吞掉整个区间
                setLongIfPresent(itemBuilder::setAnnDate, fundNav.getAnnDate());
                setLongIfPresent(itemBuilder::setNavDate, fundNav.getNavDate());
                setDoubleIfPresent(itemBuilder::setUnitNav, fundNav.getUnitNav());
                setDoubleIfPresent(itemBuilder::setAdjNav, fundNav.getAdjNav());
                setDoubleIfPresent(itemBuilder::setAccumNav, fundNav.getAccumNav());
                setDoubleIfPresent(itemBuilder::setAccumDiv, fundNav.getAccumDiv());
                setDoubleIfPresent(itemBuilder::setNetAsset, fundNav.getNetAsset());
                setDoubleIfPresent(itemBuilder::setTotalNetAsset, fundNav.getTotalNetAsset());
                responseBuilder.addItems(itemBuilder.build());
            }
            return responseBuilder.build();
        } catch (Exception e) {
            log.error("Error occurred while converting fund nav data to protobuf for tsCode: {}", tsCode, e);
            // 转换错误时返回空响应
            return DomesticFundNavsByTsCodeAndDateRangeResponse.newBuilder().build();
        }
    }

    @Override
    public DomesticEtfShareSizesByTsCodeAndDateRangeResponse getDomesticEtfShareSizesByTsCodeAndDateRange(
            DomesticEtfShareSizesByTsCodeAndDateRangeRequest request) {
        String tsCode = request.getTsCode();
        long startDateTimestamp = request.getStartDateTimestamp();
        long endDateTimestamp = request.getEndDateTimestamp();

        List<EtfShareSize> rows;
        try {
            rows = fundQueryService.getEtfShareSizes(tsCode, startDateTimestamp, endDateTimestamp);
        } catch (Exception e) {
            log.error("Error getting ETF share size for tsCode: {}, range: {}-{}",
                    tsCode, startDateTimestamp, endDateTimestamp, e);
            return DomesticEtfShareSizesByTsCodeAndDateRangeResponse.newBuilder().build();
        }

        DomesticEtfShareSizesByTsCodeAndDateRangeResponse.Builder responseBuilder =
                DomesticEtfShareSizesByTsCodeAndDateRangeResponse.newBuilder();
        if (rows == null || rows.isEmpty()) {
            log.warn("ETF share size not found for tsCode: {}, range: {}-{}",
                    tsCode, startDateTimestamp, endDateTimestamp);
            return responseBuilder.build();
        }

        for (EtfShareSize row : rows) {
            if (row == null) {
                continue;
            }
            DomesticEtfShareSizeItem.Builder item = DomesticEtfShareSizeItem.newBuilder()
                    .setTsCode(nullToEmpty(row.getTsCode()));
            setLongIfPresent(item::setTradeDate, row.getTradeDate());
            setStringIfPresent(item::setEtfName, row.getEtfName());
            setDoubleIfPresent(item::setTotalShare, row.getTotalShare());
            setDoubleIfPresent(item::setTotalSize, row.getTotalSize());
            setDoubleIfPresent(item::setNav, row.getNav());
            setDoubleIfPresent(item::setClose, row.getClose());
            setStringIfPresent(item::setExchange, row.getExchange());
            responseBuilder.addItems(item.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticFundSearchResponse searchDomesticFundInfo(DomesticFundSearchRequest request) {
        String query = request.getQuery();
        if (query == null || query.trim().isEmpty()) {
            return DomesticFundSearchResponse.newBuilder().build();
        }
        String normalizedQuery = query.trim();

        List<FundInfo> fundInfoList;
        try {
            fundInfoList = fundQueryService.searchFunds(normalizedQuery, SEARCH_LIMIT);
        } catch (Exception e) {
            log.error("Error occurred while searching fund info with query: {}", normalizedQuery, e);
            // 搜索异常时返回空响应而不是 null
            return DomesticFundSearchResponse.newBuilder().build();
        }

        try {
            DomesticFundSearchResponse.Builder responseBuilder =
                    DomesticFundSearchResponse.newBuilder();
            for (FundInfo fundInfo : fundInfoList) {
                if (fundInfo == null) {
                    continue;
                }
                DomesticFundInfoSimpleItem.Builder itemBuilder = DomesticFundInfoSimpleItem.newBuilder()
                        .setTsCode(nullToEmpty(fundInfo.getTsCode()))
                        .setName(nullToEmpty(fundInfo.getName()));
                setStringIfPresent(itemBuilder::setManagement, fundInfo.getManagement());
                setStringIfPresent(itemBuilder::setFundType, fundInfo.getFundType());
                setLongIfPresent(itemBuilder::setFoundDate, fundInfo.getFoundDate());
                setStringIfPresent(itemBuilder::setBenchmark, fundInfo.getBenchmark());
                responseBuilder.addItems(itemBuilder.build());
            }
            return responseBuilder.build();
        } catch (Exception e) {
            log.error("Error occurred while converting fund search data to protobuf for query: {}",
                    normalizedQuery, e);
            // 转换错误时返回空响应
            return DomesticFundSearchResponse.newBuilder().build();
        }
    }

    @Override
    public DomesticFundPortfolioByTsCodeAndDateRangeResponse getDomesticFundPortfolioByTsCodeAndDateRange(
            DomesticFundPortfolioByTsCodeAndDateRangeRequest request) {
        String tsCode = request.getTsCode();
        long startDateTimestamp = request.getStartDateTimestamp();
        long endDateTimestamp = request.getEndDateTimestamp();

        List<FundPortfolio> fundPortfolioList;
        try {
            fundPortfolioList = fundQueryService.getFundPortfolio(
                    tsCode, startDateTimestamp, endDateTimestamp);
        } catch (Exception e) {
            log.error("Error occurred while getting fund portfolio for tsCode: {}, dateRange: {}-{}",
                    tsCode, startDateTimestamp, endDateTimestamp, e);
            // 返回空响应而不是 null
            return DomesticFundPortfolioByTsCodeAndDateRangeResponse.newBuilder().build();
        }

        if (fundPortfolioList == null || fundPortfolioList.isEmpty()) {
            log.warn("Fund portfolio data not found for tsCode: {}, dateRange: {}-{}",
                    tsCode, startDateTimestamp, endDateTimestamp);
            return DomesticFundPortfolioByTsCodeAndDateRangeResponse.newBuilder().build();
        }

        try {
            DomesticFundPortfolioByTsCodeAndDateRangeResponse.Builder responseBuilder =
                    DomesticFundPortfolioByTsCodeAndDateRangeResponse.newBuilder();
            for (FundPortfolio fundPortfolio : fundPortfolioList) {
                if (fundPortfolio == null) {
                    continue;
                }
                DomesticFundPortfolioItem.Builder itemBuilder = DomesticFundPortfolioItem.newBuilder()
                        .setTsCode(nullToEmpty(fundPortfolio.getTsCode()))
                        .setSymbol(nullToEmpty(fundPortfolio.getSymbol()));
                setLongIfPresent(itemBuilder::setAnnDate, fundPortfolio.getAnnDate());
                setLongIfPresent(itemBuilder::setEndDate, fundPortfolio.getEndDate());
                setDoubleIfPresent(itemBuilder::setMkv, fundPortfolio.getMkv());
                setDoubleIfPresent(itemBuilder::setAmount, fundPortfolio.getAmount());
                setDoubleIfPresent(itemBuilder::setSktMkvRatio, fundPortfolio.getStkMkvRatio());
                setDoubleIfPresent(itemBuilder::setSktFloatRatio, fundPortfolio.getStkFloatRatio());
                responseBuilder.addItems(itemBuilder.build());
            }
            return responseBuilder.build();
        } catch (Exception e) {
            log.error("Error occurred while converting fund portfolio data to protobuf for tsCode: {}",
                    tsCode, e);
            // 转换错误时返回空响应
            return DomesticFundPortfolioByTsCodeAndDateRangeResponse.newBuilder().build();
        }
    }

    @Override
    public DomesticFundPortfolioBySymbolAndDateRangeResponse getDomesticFundPortfolioBySymbolAndDateRange(
            DomesticFundPortfolioBySymbolAndDateRangeRequest request) {
        String symbol = request.getSymbol();
        long startDateTimestamp = request.getStartDateTimestamp();
        long endDateTimestamp = request.getEndDateTimestamp();

        List<FundPortfolio> fundPortfolioList;
        try {
            fundPortfolioList = fundQueryService.getFundPortfolioBySymbol(
                    symbol, startDateTimestamp, endDateTimestamp);
        } catch (Exception e) {
            log.error("Error occurred while getting fund portfolio for symbol: {}, dateRange: {}-{}",
                    symbol, startDateTimestamp, endDateTimestamp, e);
            // 返回空响应而不是 null
            return DomesticFundPortfolioBySymbolAndDateRangeResponse.newBuilder().build();
        }

        if (fundPortfolioList == null || fundPortfolioList.isEmpty()) {
            log.warn("Fund portfolio data not found for symbol: {}, dateRange: {}-{}",
                    symbol, startDateTimestamp, endDateTimestamp);
            return DomesticFundPortfolioBySymbolAndDateRangeResponse.newBuilder().build();
        }

        try {
            DomesticFundPortfolioBySymbolAndDateRangeResponse.Builder responseBuilder =
                    DomesticFundPortfolioBySymbolAndDateRangeResponse.newBuilder();
            for (FundPortfolio fundPortfolio : fundPortfolioList) {
                if (fundPortfolio == null) {
                    continue;
                }
                DomesticFundPortfolioItem.Builder itemBuilder = DomesticFundPortfolioItem.newBuilder()
                        .setTsCode(nullToEmpty(fundPortfolio.getTsCode()))
                        .setSymbol(nullToEmpty(fundPortfolio.getSymbol()));
                setLongIfPresent(itemBuilder::setAnnDate, fundPortfolio.getAnnDate());
                setLongIfPresent(itemBuilder::setEndDate, fundPortfolio.getEndDate());
                setDoubleIfPresent(itemBuilder::setMkv, fundPortfolio.getMkv());
                setDoubleIfPresent(itemBuilder::setAmount, fundPortfolio.getAmount());
                setDoubleIfPresent(itemBuilder::setSktMkvRatio, fundPortfolio.getStkMkvRatio());
                setDoubleIfPresent(itemBuilder::setSktFloatRatio, fundPortfolio.getStkFloatRatio());
                responseBuilder.addItems(itemBuilder.build());
            }
            return responseBuilder.build();
        } catch (Exception e) {
            log.error("Error occurred while converting fund portfolio data to protobuf for symbol: {}",
                    symbol, e);
            // 转换错误时返回空响应
            return DomesticFundPortfolioBySymbolAndDateRangeResponse.newBuilder().build();
        }
    }

    // ========== 空值工具 ==========

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private void setStringIfPresent(Consumer<String> setter, String value) {
        if (value != null) {
            setter.accept(value);
        }
    }

    private void setLongIfPresent(LongConsumer setter, Long value) {
        if (value != null) {
            setter.accept(value);
        }
    }

    private void setDoubleIfPresent(DoubleConsumer setter, Double value) {
        if (value != null) {
            setter.accept(value);
        }
    }
}
