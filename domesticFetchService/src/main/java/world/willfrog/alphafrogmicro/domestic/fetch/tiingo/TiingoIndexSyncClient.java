package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.OffExchangeAssetService;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.TriggerSearchIndexSyncRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * 窗口写库成功后异步触发检索同步。RPC 失败只记日志，不回滚行情、不改游标。
 */
@Component
@Slf4j
public class TiingoIndexSyncClient {

    private final ObjectProvider<OnExchangeAssetCoreService> stocks;
    private final ObjectProvider<OffExchangeAssetService> funds;
    private final Executor executor;

    @Autowired
    public TiingoIndexSyncClient(ObjectProvider<OnExchangeAssetCoreService> stocks,
                                 ObjectProvider<OffExchangeAssetService> funds) {
        this(stocks, funds, Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "tiingo-index-sync");
            thread.setDaemon(true);
            return thread;
        }));
    }

    public TiingoIndexSyncClient(ObjectProvider<OnExchangeAssetCoreService> stocks,
                                 ObjectProvider<OffExchangeAssetService> funds,
                                 Executor executor) {
        this.stocks = stocks;
        this.funds = funds;
        this.executor = executor;
    }

    public void triggerUsStocksAsync() {
        CompletableFuture.runAsync(() -> {
            OnExchangeAssetCoreService service = stocks.getIfAvailable();
            if (service == null) {
                log.warn("OnExchangeAssetCoreService 未注入，跳过 us_stocks 索引触发");
                return;
            }
            try {
                var response = service.triggerUsStocksIndexSync(
                        world.willfrog.alphafrogmicro.asset.idl.onexchange.TriggerSearchIndexSyncRequest
                                .getDefaultInstance());
                log.info("triggerUsStocksIndexSync accepted={} reason={}",
                        response.getAccepted(), response.getReason());
            } catch (RuntimeException e) {
                log.error("triggerUsStocksIndexSync 失败，已写入的行情不回滚", e);
            }
        }, executor);
    }

    public void triggerUsFundsAsync() {
        CompletableFuture.runAsync(() -> {
            OffExchangeAssetService service = funds.getIfAvailable();
            if (service == null) {
                log.warn("OffExchangeAssetService 未注入，跳过 us_funds 索引触发");
                return;
            }
            try {
                var response = service.triggerUsFundsIndexSync(
                        TriggerSearchIndexSyncRequest.getDefaultInstance());
                log.info("triggerUsFundsIndexSync accepted={} reason={}",
                        response.getAccepted(), response.getReason());
            } catch (RuntimeException e) {
                log.error("triggerUsFundsIndexSync 失败，已写入的净值不回滚", e);
            }
        }, executor);
    }
}
