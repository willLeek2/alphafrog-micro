package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class UnreadyStrictBacktestEngineTest {

    @Test
    void executeThrowsNotReadyAndDoesNotValidateOrder() {
        UnreadyStrictBacktestEngine engine = spy(new UnreadyStrictBacktestEngine());

        EngineNotReadyException error = assertThrows(
                EngineNotReadyException.class,
                () -> engine.execute(new BacktestEngineInput(11L, "user-1", "{}")));

        assertEquals("严格回测引擎未就绪", error.getMessage());
        verify(engine, never()).validateOrder(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void validateOrderDoesNotThrow() {
        UnreadyStrictBacktestEngine engine = new UnreadyStrictBacktestEngine();
        assertDoesNotThrow(() ->
                engine.validateOrder("600900.SH", OrderSide.BUY, new BigDecimal("100"), new BigDecimal("1000")));
    }
}
