package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;
import world.willfrog.alphafrogmicro.domestic.fetch.utils.DomesticStockStoreUtils;
import world.willfrog.alphafrogmicro.domestic.fetch.utils.TuShareRequestUtils;
import world.willfrog.alphafrogmicro.domestic.idl.*;
import world.willfrog.alphafrogmicro.domestic.idl.DubboDomesticStockFetchServiceTriple.*;

import java.util.HashMap;
import java.util.Map;

@Service
@DubboService
@Slf4j
public class DomesticStockFetchServiceImpl extends DomesticStockFetchServiceImplBase {

    static final int DIVIDEND_PAGE_LIMIT = 2000;
    static final int STK_LIMIT_PAGE_LIMIT = 5800;
    static final int PAGE_TRUNCATED = -4;

    private final TuShareRequestUtils tuShareRequestUtils;
    private final DomesticStockStoreUtils domesticStockStoreUtils;
    private final CorporateActionStore corporateActionStore;

    public DomesticStockFetchServiceImpl(TuShareRequestUtils tuShareRequestUtils,
                                         DomesticStockStoreUtils domesticStockStoreUtils,
                                         CorporateActionStore corporateActionStore) {
        this.tuShareRequestUtils = tuShareRequestUtils;
        this.domesticStockStoreUtils = domesticStockStoreUtils;
        this.corporateActionStore = corporateActionStore;
    }

    @Override
    public DomesticStockDailyFetchByTradeDateResponse fetchStockDailyByTradeDate(
            DomesticStockDailyFetchByTradeDateRequest request
    ) {
        long tradeDateTimestamp = request.getTradeDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        String tradeDate = DateConvertUtils.convertTimestampToString(tradeDateTimestamp, "yyyyMMdd");

//        if (log.isDebugEnabled()) {
//            log.debug("stock_daily request trade_date={} offset={} limit={}", tradeDate, offset, limit);
//        }

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "daily");
        queryParams.put("trade_date", tradeDate);
        queryParams.put("limit", limit);
        queryParams.put("offset", offset);
        params.put("fields", "ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg," +
                "vol,amount");
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockDailyFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");
//        if (log.isDebugEnabled()) {
//            log.debug("stock_daily response items={} fields={}", data == null ? 0 : data.size(),
//                    fields == null ? 0 : fields.size());
//        }

        int result = domesticStockStoreUtils.storeStockDailyByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockDailyFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        } else {
//            if (log.isDebugEnabled()) {
//                log.debug("stock_daily stored_rows={}", result);
//            }
            return DomesticStockDailyFetchByTradeDateResponse.newBuilder().setStatus("success")
                    .setFetchedItemsCount(result).build();
        }
    }

    @Override
    public DomesticStockInfoFetchByMarketResponse fetchStockInfoByMarket(
            DomesticStockInfoFetchByMarketRequest request
    ) {
        String market = request.getMarket();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "stock_basic");
        if (market != null && !market.isBlank()) {
            queryParams.put("exchange", market);
        }
        queryParams.put("limit", limit);
        queryParams.put("offset", offset);
        params.put("fields", "ts_code,symbol,name,area,industry,fullname,enname,cnspell,market,exchange,curr_type," +
                "list_status,list_date,delist_date,is_hs,act_name, act_ent_type");
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockInfoFetchByMarketResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockInfoByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockInfoFetchByMarketResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        } else {
            return DomesticStockInfoFetchByMarketResponse.newBuilder().setStatus("success")
                    .setFetchedItemsCount(result).build();
        }
    }

    public int fetchStockDailyByDateRange(long startDateTimestamp, long endDateTimestamp, int offset, int limit) {
        String startDate = DateConvertUtils.convertTimestampToString(startDateTimestamp, "yyyyMMdd");
        String endDate = DateConvertUtils.convertTimestampToString(endDateTimestamp, "yyyyMMdd");

        // TuShare daily：可不指定 ts_code，仅 start_date、end_date 与 offset、limit 分页
        try {
            Map<String, Object> params = new HashMap<>();
            Map<String, Object> queryParams = new HashMap<>();

            params.put("api_name", "daily");
            queryParams.put("start_date", startDate);
            queryParams.put("end_date", endDate);
            queryParams.put("offset", offset);
            queryParams.put("limit", limit);
            params.put("fields", "ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg," +
                    "vol,amount");
            params.put("params", queryParams);

            JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

            if (response == null) {
                return -1;
            }

            JSONArray data = response.getJSONObject("data").getJSONArray("items");
            JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

            int result = domesticStockStoreUtils.storeStockDailyByRawTuShareOutput(data, fields);

            if (result < 0) {
                log.error("Failed to store stock daily data for date range {}..{}", startDate, endDate);
                return -2;
            }
            return result;
        } catch (TaskCancelledException | LimitExceededException e) {
            // 取消/超限必须向上冒泡，交给消费端生成 cancelled/timeout 结果
            throw e;
        } catch (Exception e) {
            log.error("Failed to fetch stock daily data by date range", e);
            return -1;
        }
    }

    // ==================== PR #35 新增：股票财务数据爬取方法 ====================

    // 4.2 利润表爬取
    @Override
    public DomesticStockIncomeFetchByPeriodResponse fetchStockIncomeByPeriod(
            DomesticStockIncomeFetchByPeriodRequest request) {
        
        String period = request.getPeriod();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "income_vip");
        queryParams.put("period", period);
        queryParams.put("report_type", "1");  // 合并报表
        queryParams.put("limit", limit > 0 ? limit : 3000);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockIncomeFetchByPeriodResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockIncomeByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockIncomeFetchByPeriodResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockIncomeFetchByPeriodResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.3 资产负债表爬取
    @Override
    public DomesticStockBalancesheetFetchByPeriodResponse fetchStockBalancesheetByPeriod(
            DomesticStockBalancesheetFetchByPeriodRequest request) {
        
        String period = request.getPeriod();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "balancesheet_vip");
        queryParams.put("period", period);
        queryParams.put("report_type", "1");  // 合并报表
        queryParams.put("limit", limit > 0 ? limit : 3000);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockBalancesheetFetchByPeriodResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockBalancesheetByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockBalancesheetFetchByPeriodResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockBalancesheetFetchByPeriodResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.4 现金流量表爬取
    @Override
    public DomesticStockCashflowFetchByPeriodResponse fetchStockCashflowByPeriod(
            DomesticStockCashflowFetchByPeriodRequest request) {
        
        String period = request.getPeriod();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "cashflow_vip");
        queryParams.put("period", period);
        queryParams.put("report_type", "1");  // 合并报表
        queryParams.put("limit", limit > 0 ? limit : 3000);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockCashflowFetchByPeriodResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockCashflowByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockCashflowFetchByPeriodResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockCashflowFetchByPeriodResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.5 业绩预告爬取
    @Override
    public DomesticStockForecastFetchByDateRangeResponse fetchStockForecastByDateRange(
            DomesticStockForecastFetchByDateRangeRequest request) {
        
        String startDate = request.getStartDate();
        String endDate = request.getEndDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "forecast_vip");
        queryParams.put("start_date", startDate);
        queryParams.put("end_date", endDate);
        queryParams.put("limit", limit > 0 ? limit : 3000);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockForecastFetchByDateRangeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockForecastByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockForecastFetchByDateRangeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockForecastFetchByDateRangeResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.6 业绩快报爬取
    @Override
    public DomesticStockExpressFetchByDateRangeResponse fetchStockExpressByDateRange(
            DomesticStockExpressFetchByDateRangeRequest request) {
        
        String startDate = request.getStartDate();
        String endDate = request.getEndDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "express_vip");
        queryParams.put("start_date", startDate);
        queryParams.put("end_date", endDate);
        queryParams.put("limit", limit > 0 ? limit : 3000);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockExpressFetchByDateRangeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockExpressByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockExpressFetchByDateRangeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockExpressFetchByDateRangeResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.7 卖方盈利预测爬取
    @Override
    public DomesticStockReportRcFetchByDateRangeResponse fetchStockReportRcByDateRange(
            DomesticStockReportRcFetchByDateRangeRequest request) {
        
        String startDate = request.getStartDate();
        String endDate = request.getEndDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "report_rc");
        queryParams.put("start_date", startDate);
        queryParams.put("end_date", endDate);
        queryParams.put("limit", limit > 0 ? limit : 3000);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockReportRcFetchByDateRangeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockReportRcByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockReportRcFetchByDateRangeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockReportRcFetchByDateRangeResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.8 个股资金流向爬取
    @Override
    public DomesticStockMoneyflowFetchByTradeDateResponse fetchStockMoneyflowByTradeDate(
            DomesticStockMoneyflowFetchByTradeDateRequest request) {
        
        String tradeDate = request.getTradeDate();
        String startDate = request.getStartDate();
        String endDate = request.getEndDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "moneyflow");
        
        // 优先使用 trade_date，如果不存在则使用 start_date/end_date 组合
        if (tradeDate != null && !tradeDate.isBlank()) {
            queryParams.put("trade_date", tradeDate);
        }
        if (startDate != null && !startDate.isBlank()) {
            queryParams.put("start_date", startDate);
        }
        if (endDate != null && !endDate.isBlank()) {
            queryParams.put("end_date", endDate);
        }
        if (offset > 0) {
            queryParams.put("offset", offset);
        }
        if (limit > 0) {
            queryParams.put("limit", limit);
        }
        
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockMoneyflowFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockMoneyflowByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockMoneyflowFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockMoneyflowFetchByTradeDateResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.9 前十大股东爬取
    @Override
    public DomesticStockTop10HoldersFetchByTsCodeResponse fetchStockTop10HoldersByTsCode(
            DomesticStockTop10HoldersFetchByTsCodeRequest request) {
        
        String tsCode = request.getTsCode();
        String startDate = request.getStartDate();
        String endDate = request.getEndDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "top10_holders");
        queryParams.put("ts_code", tsCode);
        if (startDate != null && !startDate.isBlank()) {
            queryParams.put("start_date", startDate);
        }
        if (endDate != null && !endDate.isBlank()) {
            queryParams.put("end_date", endDate);
        }
        queryParams.put("limit", limit > 0 ? limit : 100);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockTop10HoldersFetchByTsCodeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockTop10HoldersByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockTop10HoldersFetchByTsCodeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockTop10HoldersFetchByTsCodeResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.10 限售股解禁爬取
    @Override
    public DomesticStockShareFloatFetchByDateRangeResponse fetchStockShareFloatByDateRange(
            DomesticStockShareFloatFetchByDateRangeRequest request) {
        
        String startDate = request.getStartDate();
        String endDate = request.getEndDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "share_float");
        queryParams.put("start_date", startDate);
        queryParams.put("end_date", endDate);
        queryParams.put("limit", limit > 0 ? limit : 6000);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockShareFloatFetchByDateRangeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStockShareFloatByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockShareFloatFetchByDateRangeResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(result).build();
        }
        return DomesticStockShareFloatFetchByDateRangeResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // ==================== 批量拉取全部股票日线（历史数据初始化） ====================
    @Override
    public DomesticStockDailyFetchAllByDateRangeResponse fetchStockDailyAllByDateRange(
            DomesticStockDailyFetchAllByDateRangeRequest request) {
        
        String startDate = request.getStartDate();
        String endDate = request.getEndDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        // 如果 limit 未提供或为 0，使用默认值
        int effectiveLimit = limit > 0 ? limit : 6000;
        if (limit <= 0) {
            log.warn("未提供 limit 参数，stock_daily (all by date range) 使用默认页大小 6000");
        }

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "daily");
        if (startDate != null && !startDate.isBlank()) {
            queryParams.put("start_date", startDate);
        }
        if (endDate != null && !endDate.isBlank()) {
            queryParams.put("end_date", endDate);
        }
        queryParams.put("offset", offset);
        queryParams.put("limit", effectiveLimit);
        params.put("fields", "ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg,vol,amount");
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStockDailyFetchAllByDateRangeResponse.newBuilder()
                    .setStatus("failure").setFetchedItemsCount(-1).build();
        }

        // 检查 TuShare 返回的错误码
        Integer code = response.getInteger("code");
        String msg = response.getString("msg");
        if (code != null && code != 0) {
            log.error("TuShare API 返回错误: code={}, msg={}, 请求参数: start_date={}, end_date={}, offset={}, limit={}", 
                    code, msg, startDate, endDate, offset, effectiveLimit);
            return DomesticStockDailyFetchAllByDateRangeResponse.newBuilder()
                    .setStatus("failure").setFetchedItemsCount(-4).build();
        }

        JSONObject responseData = response.getJSONObject("data");
        if (responseData == null) {
            log.error("TuShare API 返回的 data 为空，请求参数: start_date={}, end_date={}, offset={}, limit={}", 
                    startDate, endDate, offset, effectiveLimit);
            return DomesticStockDailyFetchAllByDateRangeResponse.newBuilder()
                    .setStatus("failure").setFetchedItemsCount(-2).build();
        }

        JSONArray data = responseData.getJSONArray("items");
        JSONArray fields = responseData.getJSONArray("fields");
        
        if (data == null || fields == null) {
            log.error("TuShare API 返回的 items 或 fields 为空，请求参数: start_date={}, end_date={}, offset={}, limit={}", 
                    startDate, endDate, offset, effectiveLimit);
            return DomesticStockDailyFetchAllByDateRangeResponse.newBuilder()
                    .setStatus("failure").setFetchedItemsCount(-3).build();
        }

        int result = domesticStockStoreUtils.storeStockDailyByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStockDailyFetchAllByDateRangeResponse.newBuilder()
                    .setStatus("failure").setFetchedItemsCount(result).build();
        }
        return DomesticStockDailyFetchAllByDateRangeResponse.newBuilder()
                .setStatus("success").setFetchedItemsCount(result).build();
    }

    // ==================== 指标库扩充新增：每日指标 / 复权因子 / 转债日线 / AH 比价 ====================

    @Override
    public DomesticDailyBasicFetchByTradeDateResponse fetchDailyBasicByTradeDate(
            DomesticDailyBasicFetchByTradeDateRequest request
    ) {
        long tradeDateTimestamp = request.getTradeDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        String tradeDate = DateConvertUtils.convertTimestampToString(tradeDateTimestamp, "yyyyMMdd");

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "daily_basic");
        queryParams.put("trade_date", tradeDate);
        queryParams.put("limit", limit);
        queryParams.put("offset", offset);
        // 每日指标接口返回的 close 不入库，收盘价用日线表已有 close 列
        params.put("fields", "ts_code,trade_date,turnover_rate,turnover_rate_f,volume_ratio," +
                "pe,pe_ttm,pb,ps,ps_ttm,dv_ratio,dv_ttm," +
                "total_share,float_share,free_share,total_mv,circ_mv,limit_status");
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticDailyBasicFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeDailyBasicByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticDailyBasicFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }
        return DomesticDailyBasicFetchByTradeDateResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    @Override
    public DomesticAdjFactorFetchByTradeDateResponse fetchAdjFactorByTradeDate(
            DomesticAdjFactorFetchByTradeDateRequest request
    ) {
        long tradeDateTimestamp = request.getTradeDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        String tradeDate = DateConvertUtils.convertTimestampToString(tradeDateTimestamp, "yyyyMMdd");

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "adj_factor");
        queryParams.put("trade_date", tradeDate);
        queryParams.put("limit", limit);
        queryParams.put("offset", offset);
        params.put("fields", "ts_code,trade_date,adj_factor");
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticAdjFactorFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeAdjFactorByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticAdjFactorFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }
        return DomesticAdjFactorFetchByTradeDateResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    @Override
    public DomesticCbDailyFetchByTradeDateResponse fetchCbDailyByTradeDate(
            DomesticCbDailyFetchByTradeDateRequest request
    ) {
        long tradeDateTimestamp = request.getTradeDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        String tradeDate = DateConvertUtils.convertTimestampToString(tradeDateTimestamp, "yyyyMMdd");

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "cb_daily");
        queryParams.put("trade_date", tradeDate);
        queryParams.put("limit", limit);
        queryParams.put("offset", offset);
        params.put("fields", "ts_code,trade_date,pre_close,open,high,low,close,change,pct_chg," +
                "vol,amount,bond_value,bond_over_rate,cb_value,cb_over_rate");
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticCbDailyFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeCbDailyByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticCbDailyFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }
        return DomesticCbDailyFetchByTradeDateResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    @Override
    public DomesticStkAhFetchByTradeDateResponse fetchStkAhByTradeDate(
            DomesticStkAhFetchByTradeDateRequest request
    ) {
        long tradeDateTimestamp = request.getTradeDate();
        int offset = request.getOffset();
        int limit = request.getLimit();

        String tradeDate = DateConvertUtils.convertTimestampToString(tradeDateTimestamp, "yyyyMMdd");

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "stk_ah_comparison");
        queryParams.put("trade_date", tradeDate);
        queryParams.put("limit", limit);
        queryParams.put("offset", offset);
        params.put("fields", "ts_code,hk_code,trade_date,close,hk_close,pct_chg,hk_pct_chg," +
                "ah_comparison,ah_premium");
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticStkAhFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeStkAhByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticStkAhFetchByTradeDateResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }
        return DomesticStkAhFetchByTradeDateResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    // 4.15 财务指标爬取（fina_indicator_vip，按报告期）
    // limit 默认 8000：一个报告期全市场约 5600 行（生产库 alphafrog_stock_info 实测 5601 只），
    // 一页装得下；仍由 flow 配置的 offset_range 排页，个股数增长后不会静默截断。
    @Override
    public DomesticFinaIndicatorFetchByPeriodResponse fetchFinaIndicatorByPeriod(
            DomesticFinaIndicatorFetchByPeriodRequest request) {

        String period = request.getPeriod();
        int offset = request.getOffset();
        int limit = request.getLimit();

        Map<String, Object> params = new HashMap<>();
        Map<String, Object> queryParams = new HashMap<>();

        params.put("api_name", "fina_indicator_vip");
        queryParams.put("period", period);
        queryParams.put("limit", limit > 0 ? limit : 8000);
        queryParams.put("offset", offset);
        params.put("params", queryParams);

        JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);

        if (response == null) {
            return DomesticFinaIndicatorFetchByPeriodResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }

        JSONArray data = response.getJSONObject("data").getJSONArray("items");
        JSONArray fields = response.getJSONObject("data").getJSONArray("fields");

        int result = domesticStockStoreUtils.storeFinaIndicatorByRawTuShareOutput(data, fields);

        if (result < 0) {
            return DomesticFinaIndicatorFetchByPeriodResponse.newBuilder().setStatus("failure")
                    .setFetchedItemsCount(-1).build();
        }
        return DomesticFinaIndicatorFetchByPeriodResponse.newBuilder().setStatus("success")
                .setFetchedItemsCount(result).build();
    }

    public int fetchStockDividendByTsCode(String tsCode, int offset, int limit) {
        return fetchPaged("dividend", Map.of("ts_code", tsCode),
                offset, positiveOr(limit, DIVIDEND_PAGE_LIMIT), DIVIDEND_PAGE_LIMIT,
                TruncationPolicy.CONTINUE, corporateActionStore::storeDividend);
    }

    public int fetchStockDividendByAnnDate(String annDate, int offset, int limit) {
        return fetchPaged("dividend", Map.of("ann_date", annDate),
                offset, positiveOr(limit, DIVIDEND_PAGE_LIMIT), DIVIDEND_PAGE_LIMIT,
                TruncationPolicy.ABORT, corporateActionStore::storeDividend);
    }

    public int fetchStockDividendByImpAnnDate(String impAnnDate, int offset, int limit) {
        return fetchPaged("dividend", Map.of("imp_ann_date", impAnnDate),
                offset, positiveOr(limit, DIVIDEND_PAGE_LIMIT), DIVIDEND_PAGE_LIMIT,
                TruncationPolicy.ABORT, corporateActionStore::storeDividend);
    }

    public int fetchStkLimitByTradeDate(String tradeDate, int offset, int limit) {
        return fetchPaged("stk_limit", Map.of("trade_date", tradeDate),
                offset, positiveOr(limit, STK_LIMIT_PAGE_LIMIT), STK_LIMIT_PAGE_LIMIT,
                TruncationPolicy.ABORT, corporateActionStore::storeStkLimit);
    }

    public int fetchStkLimitByTsCode(String tsCode, String startDate, String endDate, int offset, int limit) {
        Map<String, Object> query = new HashMap<>();
        query.put("ts_code", tsCode);
        if (startDate != null && !startDate.isBlank()) {
            query.put("start_date", startDate);
        } else {
            query.put("start_date", "20170101");
        }
        if (endDate != null && !endDate.isBlank()) {
            query.put("end_date", endDate);
        }
        return fetchPaged("stk_limit", query,
                offset, positiveOr(limit, STK_LIMIT_PAGE_LIMIT), STK_LIMIT_PAGE_LIMIT,
                TruncationPolicy.CONTINUE, corporateActionStore::storeStkLimit);
    }

    public int fetchStockNamechangeByTsCode(String tsCode, int offset, int limit) {
        return fetchPaged("namechange", Map.of("ts_code", tsCode),
                offset, positiveOr(limit, 5000), 5000,
                TruncationPolicy.CONTINUE, corporateActionStore::storeNamechange);
    }

    public int fetchStockNamechangeByDateWindow(String startDate, String endDate, int offset, int limit) {
        Map<String, Object> query = new HashMap<>();
        query.put("start_date", startDate);
        query.put("end_date", endDate);
        return fetchPaged("namechange", query,
                offset, positiveOr(limit, 5000), 5000,
                TruncationPolicy.ABORT, corporateActionStore::storeNamechange);
    }

    private int fetchPaged(String apiName, Map<String, Object> queryParams,
                           int offset, int pageLimit, int truncationSize,
                           TruncationPolicy truncationPolicy, StoreFn storeFn) {
        int total = 0;
        int currentOffset = Math.max(offset, 0);
        while (true) {
            Map<String, Object> params = new HashMap<>();
            params.put("api_name", apiName);
            Map<String, Object> pageQuery = new HashMap<>(queryParams);
            pageQuery.put("limit", pageLimit);
            pageQuery.put("offset", currentOffset);
            params.put("params", pageQuery);
            JSONObject response = tuShareRequestUtils.createTusharePostRequest(params);
            if (response == null || response.getJSONObject("data") == null) {
                return total == 0 ? -1 : total;
            }
            JSONArray data = response.getJSONObject("data").getJSONArray("items");
            JSONArray fields = response.getJSONObject("data").getJSONArray("fields");
            int pageSize = data == null ? 0 : data.size();
            if (pageSize == truncationSize && truncationPolicy == TruncationPolicy.ABORT) {
                log.warn("TuShare {} 本页正好 {} 行，按疑似截断作废本页 offset={}", apiName, truncationSize, currentOffset);
                return PAGE_TRUNCATED;
            }
            int stored = storeFn.store(data, fields);
            if (stored < 0) {
                return total == 0 ? -1 : total;
            }
            total += stored;
            if (pageSize < pageLimit) {
                return total;
            }
            currentOffset += pageLimit;
        }
    }

    private enum TruncationPolicy {
        CONTINUE,
        ABORT
    }

    private static int positiveOr(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    @FunctionalInterface
    private interface StoreFn {
        int store(JSONArray data, JSONArray fields);
    }
}
