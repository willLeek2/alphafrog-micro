package world.willfrog.alphafrogmicro.domestic.fetch.lane;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class LaneTrafficScopePresentConditionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(UsStockDailyDao.class, () -> mock(UsStockDailyDao.class))
            .withUserConfiguration(LaneUsStockDailyDoubleWriteController.class);

    @Test
    void registersControllerWhenLaneScopeIsNonBlank() {
        runner.withPropertyValues("AF_LANE_TRAFFIC_SCOPE_ID=tracy-c03-22")
                .run(context -> assertThat(context)
                        .hasSingleBean(LaneUsStockDailyDoubleWriteController.class));
    }

    @Test
    void skipsControllerWhenLaneScopeMissingOrBlank() {
        runner.run(context -> assertThat(context)
                .doesNotHaveBean(LaneUsStockDailyDoubleWriteController.class));
        runner.withPropertyValues("AF_LANE_TRAFFIC_SCOPE_ID=")
                .run(context -> assertThat(context)
                        .doesNotHaveBean(LaneUsStockDailyDoubleWriteController.class));
        runner.withPropertyValues("AF_LANE_TRAFFIC_SCOPE_ID=   ")
                .run(context -> assertThat(context)
                        .doesNotHaveBean(LaneUsStockDailyDoubleWriteController.class));
    }
}
