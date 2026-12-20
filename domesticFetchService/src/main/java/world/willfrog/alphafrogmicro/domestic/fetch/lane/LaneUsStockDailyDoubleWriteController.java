package world.willfrog.alphafrogmicro.domestic.fetch.lane;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * 泳道一次性写入入口：同一请求对美股日线活表连续调用两次 {@code UsStockDailyDao.upsert}，
 * 中间不清理缓存、不改游标或日字节计数。入参只有标的、交易日、收盘价三样。
 * 已有行时复制其余行情列再覆盖收盘价，避免把其它列写成空值触发归档。
 * 合入共享主干前删除本目录。
 */
@RestController
@RequestMapping("/lane/us-stock-daily")
@Conditional(LaneTrafficScopePresentCondition.class)
public class LaneUsStockDailyDoubleWriteController {

    private final UsStockDailyDao usStockDailyDao;

    public LaneUsStockDailyDoubleWriteController(UsStockDailyDao usStockDailyDao) {
        this.usStockDailyDao = usStockDailyDao;
    }

    @PostMapping("/write-same-close-twice")
    public Response writeSameCloseTwice(@RequestBody Request request) {
        if (request == null) {
            throw badRequest("请求体不能为空");
        }
        String tsCode = requireTsCode(request.tsCode());
        LocalDate tradeDate = requireTradeDate(request.tradeDate());
        Double close = requireClose(request.close());

        UsStockDaily row = buildRow(tsCode, tradeDate, close);
        int firstAffectedRows = usStockDailyDao.upsert(row);
        int secondAffectedRows = usStockDailyDao.upsert(row);
        return new Response(firstAffectedRows, secondAffectedRows);
    }

    private UsStockDaily buildRow(String tsCode, LocalDate tradeDate, Double close) {
        UsStockDaily existing = usStockDailyDao.getByTsCodeAndTradeDate(tsCode, tradeDate);
        UsStockDaily row = new UsStockDaily();
        if (existing != null) {
            row.setOpen(existing.getOpen());
            row.setHigh(existing.getHigh());
            row.setLow(existing.getLow());
            row.setVolume(existing.getVolume());
            row.setAdjOpen(existing.getAdjOpen());
            row.setAdjHigh(existing.getAdjHigh());
            row.setAdjLow(existing.getAdjLow());
            row.setAdjClose(existing.getAdjClose());
            row.setAdjVolume(existing.getAdjVolume());
            row.setDivCash(existing.getDivCash());
            row.setSplitFactor(existing.getSplitFactor());
        }
        row.setTsCode(tsCode);
        row.setTradeDate(tradeDate);
        row.setClose(close);
        return row;
    }

    private static String requireTsCode(String tsCode) {
        if (tsCode == null || tsCode.isBlank()) {
            throw badRequest("ts_code 不能为空");
        }
        return tsCode.trim();
    }

    private static LocalDate requireTradeDate(String tradeDate) {
        if (tradeDate == null || tradeDate.isBlank()) {
            throw badRequest("trade_date 不能为空");
        }
        try {
            return LocalDate.parse(tradeDate.trim());
        } catch (DateTimeParseException ex) {
            throw badRequest("trade_date 格式应为 yyyy-MM-dd");
        }
    }

    private static Double requireClose(Double close) {
        if (close == null || !Double.isFinite(close)) {
            throw badRequest("close 必须是有限数字");
        }
        return close;
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(
            @JsonProperty("ts_code") String tsCode,
            @JsonProperty("trade_date") String tradeDate,
            @JsonProperty("close") Double close
    ) {
    }

    public record Response(
            @JsonProperty("first_affected_rows") int firstAffectedRows,
            @JsonProperty("second_affected_rows") int secondAffectedRows
    ) {
    }
}
