package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.TriggerSearchIndexSyncRequest;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TiingoIndexSyncClientTest {

    @AfterEach
    void clearLane() {
        LaneContext.clear();
    }

    @Test
    void asyncRpcSeesLaneTagAndExceptionDoesNotTouchCursor() {
        @SuppressWarnings("unchecked")
        ObjectProvider<OnExchangeAssetCoreService> stocks = mock(ObjectProvider.class);
        OnExchangeAssetCoreService service = mock(OnExchangeAssetCoreService.class);
        when(stocks.getIfAvailable()).thenReturn(service);
        AtomicReference<String> tag = new AtomicReference<>();
        when(service.triggerUsStocksIndexSync(any(TriggerSearchIndexSyncRequest.class))).thenAnswer(inv -> {
            tag.set(LaneContext.officialDubboTag());
            throw new RuntimeException("rpc down");
        });
        TiingoTestSupport.MemoryCursorDao cursorDao = new TiingoTestSupport.MemoryCursorDao();
        cursorDao.upsert("daily:AAPL.US", "2024-07-03");
        TiingoIndexSyncClient client = new TiingoIndexSyncClient(stocks, mock(ObjectProvider.class), Runnable::run);

        LaneContext.setTrafficScopeId("lane-x");
        client.triggerUsStocksAsync();

        assertEquals("lane-x", tag.get());
        assertEquals("2024-07-03", cursorDao.snapshot().get("daily:AAPL.US"));
        assertEquals("lane-x", LaneContext.trafficScopeId());
    }

    @Test
    void missingServiceDoesNotChangeCursor() {
        @SuppressWarnings("unchecked")
        ObjectProvider<OnExchangeAssetCoreService> stocks = mock(ObjectProvider.class);
        when(stocks.getIfAvailable()).thenReturn(null);
        TiingoTestSupport.MemoryCursorDao cursorDao = new TiingoTestSupport.MemoryCursorDao();
        cursorDao.upsert("daily:AAPL.US", "2024-07-03");
        TiingoIndexSyncClient client = new TiingoIndexSyncClient(stocks, mock(ObjectProvider.class), Runnable::run);
        client.triggerUsStocksAsync();
        assertEquals("2024-07-03", cursorDao.snapshot().get("daily:AAPL.US"));
        assertNull(LaneContext.officialDubboTag());
    }

    @Test
    void getIfAvailableExceptionDoesNotChangeCursor() {
        @SuppressWarnings("unchecked")
        ObjectProvider<OnExchangeAssetCoreService> stocks = mock(ObjectProvider.class);
        when(stocks.getIfAvailable()).thenThrow(new IllegalStateException("bean create failed"));
        TiingoTestSupport.MemoryCursorDao cursorDao = new TiingoTestSupport.MemoryCursorDao();
        cursorDao.upsert("daily:AAPL.US", "2024-07-03");
        TiingoIndexSyncClient client = new TiingoIndexSyncClient(stocks, mock(ObjectProvider.class), Runnable::run);
        client.triggerUsStocksAsync();
        assertEquals("2024-07-03", cursorDao.snapshot().get("daily:AAPL.US"));
    }
}
