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
 * 配置项 {@link #FIXED_DATE_PROPERTY} 只给测试泳道覆盖检查日期；生产出现该项时启动失败。
 */
@Configuration
public class DisciplineClockConfig {
    public static final String FIXED_DATE_PROPERTY = "alphafrog.discipline.测试专用固定检查日期";
    private static final Logger log = LoggerFactory.getLogger(DisciplineClockConfig.class);

    @Bean
    public Clock disciplineClock(
            @Value("${alphafrog.discipline.测试专用固定检查日期:}") String fixedDate,
            @Value("${AF_LANE_TAG:stable}") String laneTag) {
        return create(fixedDate, laneTag);
    }

    static Clock create(String fixedDate, String laneTag) {
        if (fixedDate == null || fixedDate.isBlank()) {
            return Clock.system(MarketCalendarPolicy.SHANGHAI);
        }
        if (isProductionLane(laneTag)) {
            throw new IllegalStateException("生产禁止配置 " + FIXED_DATE_PROPERTY);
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
