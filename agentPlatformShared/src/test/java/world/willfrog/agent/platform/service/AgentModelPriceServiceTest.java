package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.entity.AgentModelPrice;
import world.willfrog.agent.platform.exception.AgentModelPriceRejectedException;
import world.willfrog.agent.platform.mapper.AgentModelPriceMapper;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;

/**
 * 单价解析只检查选中的那个生效时间；写入拒绝更早生效时间，首版唯一约束冲突后重取序号。
 */
class AgentModelPriceServiceTest {

    private final AgentModelPriceMapper mapper = mock(AgentModelPriceMapper.class);
    private final AgentModelPriceService service = new AgentModelPriceService(mapper, (TransactionTemplate) null);
    private final OffsetDateTime calledAt = OffsetDateTime.parse("2026-12-22T08:00:00Z");
    private final OffsetDateTime earlier = OffsetDateTime.parse("2026-12-01T00:00:00Z");
    private final OffsetDateTime latest = OffsetDateTime.parse("2026-12-20T00:00:00Z");

    @BeforeEach
    void stubSeq() {
        when(mapper.selectMaxSeqForDay(any(), any())).thenReturn(0);
        when(mapper.lockByModelName(any())).thenReturn(List.of());
    }

    @Test
    void resolveEffectivePriceSelectsLatestEffectiveFromNotHistoricalCount() {
        when(mapper.selectLatestEffectiveFrom("m1", calledAt)).thenReturn(latest);
        AgentModelPrice selected = price("m1", "20261220-1", latest);
        when(mapper.selectByModelAndEffectiveFrom("m1", latest)).thenReturn(List.of(selected));

        AgentModelPriceService.EffectivePrice resolved = service.resolveEffectivePrice("m1", calledAt);

        assertThat(resolved.found()).isTrue();
        assertThat(resolved.isConflict()).isFalse();
        assertThat(resolved.price().getPriceVersion()).isEqualTo("20261220-1");
        verify(mapper, never()).selectByModelAndEffectiveFrom(eq("m1"), eq(earlier));
    }

    @Test
    void resolveEffectivePriceConflictOnlyWhenSelectedEffectiveFromHasTwoRows() {
        when(mapper.selectLatestEffectiveFrom("m1", calledAt)).thenReturn(latest);
        when(mapper.selectByModelAndEffectiveFrom("m1", latest)).thenReturn(List.of(
                price("m1", "20261220-1", latest),
                price("m1", "20261220-2", latest)));

        AgentModelPriceService.EffectivePrice resolved = service.resolveEffectivePrice("m1", calledAt);

        assertThat(resolved.found()).isFalse();
        assertThat(resolved.isConflict()).isTrue();
        assertThat(resolved.price()).isNull();
    }

    @Test
    void resolveEffectivePriceMissingWhenNoRowMatches() {
        when(mapper.selectLatestEffectiveFrom("m1", calledAt)).thenReturn(null);

        AgentModelPriceService.EffectivePrice resolved = service.resolveEffectivePrice("m1", calledAt);

        assertThat(resolved.found()).isFalse();
        assertThat(resolved.isConflict()).isFalse();
        verify(mapper, never()).selectByModelAndEffectiveFrom(any(), any());
    }

    @Test
    void insertVersionRejectsEarlierEffectiveFrom() {
        when(mapper.lockByModelName("m1")).thenReturn(List.of(price("m1", "20261220-1", latest)));
        when(mapper.selectMaxEffectiveFrom("m1")).thenReturn(latest);

        assertThatThrownBy(() -> service.insertVersion(
                "m1", earlier, BigDecimal.ONE, BigDecimal.TEN, null, "tester"))
                .isInstanceOf(AgentModelPriceRejectedException.class)
                .hasMessageContaining("早于该模型已有最大生效时间");
        verify(mapper, never()).insert(any());
    }

    @Test
    void insertVersionFirstRowWhenForUpdateFindsNothing() {
        when(mapper.lockByModelName("m1")).thenReturn(List.of());
        when(mapper.selectMaxEffectiveFrom("m1")).thenReturn(null);
        when(mapper.selectMaxSeqForDay(eq("m1"), any())).thenReturn(0);
        when(mapper.insert(any())).thenReturn(1);

        AgentModelPrice inserted = service.insertVersion(
                "m1", latest, new BigDecimal("1.00"), new BigDecimal("2.00"), null, "tester");

        assertThat(inserted.getPriceVersion()).startsWith("20261220-");
        assertThat(inserted.getPriceVersion()).isEqualTo("20261220-1");
        assertThat(inserted.getPriceUnit()).isEqualTo(AgentModelPrice.UNIT_PER_MILLION_TOKENS);
        verify(mapper).lockByModelName("m1");
        verify(mapper).insert(any());
    }

    @Test
    void insertVersionRetriesSeqAfterUniqueConflict() {
        when(mapper.lockByModelName("m1")).thenReturn(List.of());
        when(mapper.selectMaxEffectiveFrom("m1")).thenReturn(null);
        when(mapper.selectMaxSeqForDay(eq("m1"), any())).thenReturn(0, 1);
        SQLException sql = new SQLException(
                "duplicate key value violates unique constraint \"alphafrog_agent_model_price_model_name_price_version_key\"",
                "23505");
        when(mapper.insert(any()))
                .thenThrow(new DuplicateKeyException("conflict", sql))
                .thenReturn(1);

        AgentModelPrice inserted = service.insertVersion(
                "m1", latest, BigDecimal.ONE, BigDecimal.TEN, null, "tester");

        assertThat(inserted.getPriceVersion()).isEqualTo("20261220-2");
        verify(mapper, times(2)).insert(any());
        verify(mapper, times(2)).lockByModelName("m1");
        verify(mapper, times(2)).selectMaxSeqForDay(eq("m1"), any());
    }

    private static AgentModelPrice price(String model, String version, OffsetDateTime from) {
        AgentModelPrice row = new AgentModelPrice();
        row.setModelName(model);
        row.setPriceVersion(version);
        row.setEffectiveFrom(from);
        row.setInputUnitPrice(BigDecimal.ONE);
        row.setOutputUnitPrice(BigDecimal.TEN);
        return row;
    }
}
