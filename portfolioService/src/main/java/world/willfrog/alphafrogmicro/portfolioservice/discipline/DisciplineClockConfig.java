package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;

import java.time.Clock;
import java.time.LocalDate;

/**
 * 检查一次用来取「今天」的时钟。默认是上海时区的系统时钟。
 * 配置项 {@link #FIXED_DATE_PROPERTY} 只给测试泳道覆盖检查日期；名字里的 test-only 表示测试专用。
 * 生产（{@code AF_LANE_TAG} 为空或 {@code stable}）出现该项时忽略它，仍按真实日期运行，并打错误级日志。
 */
@Configuration
public class DisciplineClockConfig {
    public static final String FIXED_DATE_PROPERTY = "alphafrog.discipline.test-only-fixed-check-date";
    private static final Logger log = LoggerFactory.getLogger(DisciplineClockConfig.class);

    @Bean
    public Clock disciplineClock(
            @Value("${alphafrog.discipline.test-only-fixed-check-date:}") String fixedDate,
            @Value("${AF_LANE_TAG:stable}") String laneTag) {
        return create(fixedDate, laneTag);
    }

    static Clock create(String fixedDate, String laneTag) {
        if (fixedDate == null || fixedDate.isBlank()) {
            return Clock.system(MarketCalendarPolicy.SHANGHAI);
        }
        if (isProductionLane(laneTag)) {
            log.error("生产出现测试专用固定检查日期配置 {}={}，已忽略，检查一次仍按真实日期运行",
                    FIXED_DATE_PROPERTY, fixedDate.trim());
            return Clock.system(MarketCalendarPolicy.SHANGHAI);
        }
        LocalDate date = LocalDate.parse(fixedDate.trim());
        log.warn("测试专用固定检查日期生效，检查一次的「今天」按 {} 计算", date);
        return Clock.fixed(date.atStartOfDay(MarketCalendarPolicy.SHANGHAI).toInstant(),
                MarketCalendarPolicy.SHANGHAI);
    }

    static boolean isProductionLane(String laneTag) {
        return laneTag == null || laneTag.isBlank() || "stable".equals(laneTag.trim());
    }
}
