package world.willfrog.alphafrogmicro.domestic.fetch.lane;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LaneUsStockDailyDoubleWriteControllerTest {

    private final UsStockDailyDao dao = mock(UsStockDailyDao.class);
    private final LaneUsStockDailyDoubleWriteController controller =
            new LaneUsStockDailyDoubleWriteController(dao);

    @Test
    void existingRowCopiesQuoteColumnsThenUpsertsTwiceWithSameClose() {
        UsStockDaily existing = new UsStockDaily();
        existing.setTsCode("AAPL.US");
        existing.setTradeDate(LocalDate.of(2026, 12, 18));
        existing.setOpen(149.1);
        existing.setHigh(151.2);
        existing.setLow(148.3);
        existing.setClose(150.123456);
        existing.setVolume(100L);
        existing.setAdjOpen(149.1);
        existing.setAdjHigh(151.2);
        existing.setAdjLow(148.3);
        existing.setAdjClose(150.123456);
        existing.setAdjVolume(100L);
        existing.setDivCash(0.0);
        existing.setSplitFactor(1.0);
        when(dao.getByTsCodeAndTradeDate("AAPL.US", LocalDate.of(2026, 12, 18))).thenReturn(existing);
        when(dao.upsert(any(UsStockDaily.class))).thenReturn(1, 0);

        LaneUsStockDailyDoubleWriteController.Response response = controller.writeSameCloseTwice(
                new LaneUsStockDailyDoubleWriteController.Request(
                        " AAPL.US ", "2026-12-18", 150.123456789));

        assertEquals(1, response.firstAffectedRows());
        assertEquals(0, response.secondAffectedRows());

        ArgumentCaptor<UsStockDaily> captor = ArgumentCaptor.forClass(UsStockDaily.class);
        verify(dao, times(2)).upsert(captor.capture());
        UsStockDaily first = captor.getAllValues().get(0);
        UsStockDaily second = captor.getAllValues().get(1);
        assertSame(first, second);
        assertEquals("AAPL.US", first.getTsCode());
        assertEquals(LocalDate.of(2026, 12, 18), first.getTradeDate());
        assertEquals(150.123456789, first.getClose());
        assertEquals(149.1, first.getOpen());
        assertEquals(151.2, first.getHigh());
        assertEquals(148.3, first.getLow());
        assertEquals(100L, first.getVolume());
        assertEquals(149.1, first.getAdjOpen());
        assertEquals(151.2, first.getAdjHigh());
        assertEquals(148.3, first.getAdjLow());
        assertEquals(150.123456, first.getAdjClose());
        assertEquals(100L, first.getAdjVolume());
        assertEquals(0.0, first.getDivCash());
        assertEquals(1.0, first.getSplitFactor());
    }

    @Test
    void missingRowWritesOnlyTsCodeTradeDateAndClose() {
        when(dao.getByTsCodeAndTradeDate("AAPL.US", LocalDate.of(2026, 12, 18))).thenReturn(null);
        when(dao.upsert(any(UsStockDaily.class))).thenReturn(1, 0);

        LaneUsStockDailyDoubleWriteController.Response response = controller.writeSameCloseTwice(
                new LaneUsStockDailyDoubleWriteController.Request(
                        "AAPL.US", "2026-12-18", 150.123456789));

        assertEquals(1, response.firstAffectedRows());
        assertEquals(0, response.secondAffectedRows());
        ArgumentCaptor<UsStockDaily> captor = ArgumentCaptor.forClass(UsStockDaily.class);
        verify(dao, times(2)).upsert(captor.capture());
        UsStockDaily row = captor.getValue();
        assertEquals("AAPL.US", row.getTsCode());
        assertEquals(LocalDate.of(2026, 12, 18), row.getTradeDate());
        assertEquals(150.123456789, row.getClose());
        assertNull(row.getOpen());
        assertNull(row.getVolume());
    }

    @Test
    void rejectsBlankTsCodeMalformedDateAndNonFiniteClose() {
        assertBadRequest("ts_code 不能为空",
                new LaneUsStockDailyDoubleWriteController.Request(" ", "2026-12-18", 1.0));
        assertBadRequest("trade_date 格式应为 yyyy-MM-dd",
                new LaneUsStockDailyDoubleWriteController.Request("AAPL.US", "20261218", 1.0));
        assertBadRequest("close 必须是有限数字",
                new LaneUsStockDailyDoubleWriteController.Request("AAPL.US", "2026-12-18", Double.NaN));
        assertBadRequest("请求体不能为空", null);
    }

    private void assertBadRequest(String reason, LaneUsStockDailyDoubleWriteController.Request request) {
        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class, () -> controller.writeSameCloseTwice(request));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
        assertEquals(reason, ex.getReason());
    }
}
