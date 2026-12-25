package world.willfrog.alphafrogmicro.portfolioservice.discipline;

/**
 * 「检查一次」写入触发事件的原因编码与中文说明。账本跳过原因原样记录，不经过这里。
 */
public final class DisciplineCheckReasons {
    public static final String MULTI_CURRENCY_NAV_MISSING = "MULTI_CURRENCY_NAV_MISSING";
    public static final String CALENDAR_NOT_DUE = "CALENDAR_NOT_DUE";
    public static final String DRIFT_WITHIN_BAND = "DRIFT_WITHIN_BAND";
    public static final String INDICATOR_UNAVAILABLE = "INDICATOR_UNAVAILABLE";
    public static final String TARGET_GROUP_MISSING = "TARGET_GROUP_MISSING";
    public static final String MIN_TRADE_FILTERED = "MIN_TRADE_FILTERED";
    public static final String NAV_NOT_PUBLISHED = "NAV_NOT_PUBLISHED";
    public static final String UNSTRUCTURED_RULE = "UNSTRUCTURED_RULE";
    public static final String RULE_UNKNOWN_FIELD = "RULE_UNKNOWN_FIELD";
    public static final String CALENDAR_RECORD_MISSING = "CALENDAR_RECORD_MISSING";
    public static final String CALENDAR_QUERY_FAILED = "CALENDAR_QUERY_FAILED";
    public static final String CALENDAR_NEAREST_MISSING = "CALENDAR_NEAREST_MISSING";

    public static final String GROUP_DEFAULT = "DEFAULT";
    public static final String GROUP_ON_TRUE = "ON_TRUE";
    public static final String GROUP_ON_FALSE = "ON_FALSE";

    private DisciplineCheckReasons() {
    }

    public static String text(String code) {
        if (code == null) {
            return null;
        }
        return switch (code) {
            case MULTI_CURRENCY_NAV_MISSING -> "多币种无法给出顶层净值";
            case CALENDAR_NOT_DUE -> "固定时间表未到期";
            case DRIFT_WITHIN_BAND -> "偏离未超过阈值";
            case INDICATOR_UNAVAILABLE -> "指标不可用";
            case TARGET_GROUP_MISSING -> "目标组不存在";
            case MIN_TRADE_FILTERED -> "低于最低交易额，未发出指令";
            case NAV_NOT_PUBLISHED -> "净值尚未公布";
            case UNSTRUCTURED_RULE -> "未配置结构化规则";
            case RULE_UNKNOWN_FIELD -> "规则内容包含不认识的字段";
            case CALENDAR_RECORD_MISSING -> "无法判断：交易日历没有当天记录";
            case CALENDAR_QUERY_FAILED -> "无法判断：交易日历查询出错";
            case CALENDAR_NEAREST_MISSING -> "无法判断：找到日历记录但无法确定最近交易日";
            case DisciplineOrderPlanner.SKIP_PRICE_UNAVAILABLE -> "成交价不可用";
            default -> code;
        };
    }
}
