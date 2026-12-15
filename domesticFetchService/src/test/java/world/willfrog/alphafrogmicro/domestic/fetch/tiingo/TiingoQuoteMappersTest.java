package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsCorporateAction;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TiingoQuoteMappersTest {

    @Test
    void distributionsPreferPayDateThenPaymentDate() {
        List<UsCorporateAction> payDate = TiingoQuoteMappers.distributions("""
                [{"ticker":"AAPL","exDate":"2024-02-09","distribution":0.24,"payDate":"2024-02-15"}]
                """);
        assertEquals(1, payDate.size());
        assertEquals(LocalDate.of(2024, 2, 15), payDate.get(0).getPayDate());

        List<UsCorporateAction> paymentDate = TiingoQuoteMappers.distributions("""
                [{"ticker":"AAPL","exDate":"2024-02-09","distribution":0.24,"paymentDate":"2024-02-16"}]
                """);
        assertEquals(LocalDate.of(2024, 2, 16), paymentDate.get(0).getPayDate());
    }
}
