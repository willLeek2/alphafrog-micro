package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;

/**
 * 固定时间表是否到期。交易日由调用方注入，运行时对接境内交易日历。
 * 探针返回交易日、非交易日、没有记录、查询失败、找到记录但最近交易日为空五种结果；
 * 后三种都使本次检查无法判断，不生成买卖。
 */
public final class DisciplineCalendarDue {
    public enum DayStatus {
        TRADING,
        NOT_TRADING,
        RECORD_MISSING,
        QUERY_FAILED,
        NEAREST_MISSING
    }

    public enum Due {
        DUE,
        NOT_DUE,
        UNKNOWN
    }

    public record Result(Due due, String reasonCode) {
        static Result dueDay() {
            return new Result(Due.DUE, null);
        }

        static Result notDue() {
            return new Result(Due.NOT_DUE, DisciplineCheckReasons.CALENDAR_NOT_DUE);
        }

        static Result unknown(String reasonCode) {
            return new Result(Due.UNKNOWN, reasonCode);
        }
    }

    @FunctionalInterface
    public interface TradingDayProbe {
        DayStatus status(LocalDate date);
    }

    private final TradingDayProbe probe;

    public DisciplineCalendarDue(TradingDayProbe probe) {
        this.probe = probe;
    }

    public Result evaluate(LocalDate checkDate, DisciplineRuleJson.Calendar calendar) {
        if (checkDate == null || calendar == null) {
            return Result.notDue();
        }
        DayStatus today = probe.status(checkDate);
        Result unknown = unknownOf(today);
        if (unknown != null) {
            return unknown;
        }
        if (today != DayStatus.TRADING) {
            return Result.notDue();
        }
        return switch (calendar) {
            case WEEKLY -> firstTradingDayOfIsoWeek(checkDate);
            case MONTHLY -> lastTradingDayOfMonth(checkDate);
            case QUARTER_END -> lastTradingDayOfQuarter(checkDate);
        };
    }

    private Result firstTradingDayOfIsoWeek(LocalDate checkDate) {
        LocalDate monday = checkDate.with(DayOfWeek.MONDAY);
        for (LocalDate cursor = monday; cursor.isBefore(checkDate); cursor = cursor.plusDays(1)) {
            DayStatus status = probe.status(cursor);
            Result unknown = unknownOf(status);
            if (unknown != null) {
                return unknown;
            }
            if (status == DayStatus.TRADING) {
                return Result.notDue();
            }
        }
        return Result.dueDay();
    }

    private Result lastTradingDayOfMonth(LocalDate checkDate) {
        LocalDate lastDay = YearMonth.from(checkDate).atEndOfMonth();
        Result later = hasLaterTradingDay(checkDate, lastDay);
        if (later != null) {
            return later;
        }
        return Result.dueDay();
    }

    private Result lastTradingDayOfQuarter(LocalDate checkDate) {
        int month = checkDate.getMonthValue();
        if (month != 3 && month != 6 && month != 9 && month != 12) {
            return Result.notDue();
        }
        return lastTradingDayOfMonth(checkDate);
    }

    /**
     * 后面还有交易日时返回「未到期」；扫描窗口里无法判断时原样返回；没有更晚的交易日时返回 null。
     */
    private Result hasLaterTradingDay(LocalDate checkDate, LocalDate lastDay) {
        for (LocalDate cursor = checkDate.plusDays(1); !cursor.isAfter(lastDay); cursor = cursor.plusDays(1)) {
            DayStatus status = probe.status(cursor);
            Result unknown = unknownOf(status);
            if (unknown != null) {
                return unknown;
            }
            if (status == DayStatus.TRADING) {
                return Result.notDue();
            }
        }
        return null;
    }

    private static Result unknownOf(DayStatus status) {
        if (status == DayStatus.RECORD_MISSING) {
            return Result.unknown(DisciplineCheckReasons.CALENDAR_RECORD_MISSING);
        }
        if (status == DayStatus.QUERY_FAILED) {
            return Result.unknown(DisciplineCheckReasons.CALENDAR_QUERY_FAILED);
        }
        if (status == DayStatus.NEAREST_MISSING) {
            return Result.unknown(DisciplineCheckReasons.CALENDAR_NEAREST_MISSING);
        }
        return null;
    }
}
