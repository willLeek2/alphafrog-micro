package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;

/**
 * 固定时间表是否到期。交易日由调用方注入，测试用假日历，运行时对接境内交易日历。
 */
public final class DisciplineCalendarDue {
    @FunctionalInterface
    public interface TradingDayProbe {
        boolean isTradingDay(LocalDate date);
    }

    private final TradingDayProbe probe;

    public DisciplineCalendarDue(TradingDayProbe probe) {
        this.probe = probe;
    }

    public boolean isDue(LocalDate checkDate, DisciplineRuleJson.Calendar calendar) {
        if (checkDate == null || calendar == null || !probe.isTradingDay(checkDate)) {
            return false;
        }
        return switch (calendar) {
            case WEEKLY -> isFirstTradingDayOfIsoWeek(checkDate);
            case MONTHLY -> isLastTradingDayOfMonth(checkDate);
            case QUARTER_END -> isLastTradingDayOfQuarter(checkDate);
        };
    }

    private boolean isFirstTradingDayOfIsoWeek(LocalDate checkDate) {
        LocalDate monday = checkDate.with(DayOfWeek.MONDAY);
        for (LocalDate cursor = monday; cursor.isBefore(checkDate); cursor = cursor.plusDays(1)) {
            if (probe.isTradingDay(cursor)) {
                return false;
            }
        }
        return true;
    }

    private boolean isLastTradingDayOfMonth(LocalDate checkDate) {
        LocalDate lastDay = YearMonth.from(checkDate).atEndOfMonth();
        return !hasLaterTradingDay(checkDate, lastDay);
    }

    private boolean isLastTradingDayOfQuarter(LocalDate checkDate) {
        int month = checkDate.getMonthValue();
        if (month != 3 && month != 6 && month != 9 && month != 12) {
            return false;
        }
        return isLastTradingDayOfMonth(checkDate);
    }

    private boolean hasLaterTradingDay(LocalDate checkDate, LocalDate lastDay) {
        for (LocalDate cursor = checkDate.plusDays(1); !cursor.isAfter(lastDay); cursor = cursor.plusDays(1)) {
            if (probe.isTradingDay(cursor)) {
                return true;
            }
        }
        return false;
    }
}
