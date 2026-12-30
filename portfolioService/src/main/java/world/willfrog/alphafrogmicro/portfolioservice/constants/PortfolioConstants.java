package world.willfrog.alphafrogmicro.portfolioservice.constants;

import java.util.List;

public final class PortfolioConstants {
    private PortfolioConstants() {}

    /**
     * 分仓取值用字符串常量，不建枚举类，与组合 03 冻结输入里的 silo 字符串一致。
     * SILO_ORDER 的顺序决定分仓列表与合计时的排列，手动分仓在前。
     */
    public static final String SILO_MANUAL = "MANUAL";
    public static final String SILO_DISCIPLINE = "DISCIPLINE";
    public static final List<String> SILO_ORDER = List.of(SILO_MANUAL, SILO_DISCIPLINE);

    public static final String MESSAGE_PICK_SILO = "请选择分仓";
    public static final String MESSAGE_SILO_VALUE = "分仓只支持手动分仓或纪律分仓";
    public static final String MESSAGE_DISCIPLINE_MANUAL_INPUT =
            "纪律分仓的持仓只由规则触发产生，手工操作请在手动分仓录入";
    public static final String MESSAGE_DISCIPLINE_PAYLOAD_ONLY = "只允许更新纪律分仓的扩展字段";
    public static final String MESSAGE_PAYLOAD_JSON_OBJECT = "扩展字段必须是 JSON 对象";
    public static final String MESSAGE_CROSS_SILO_UPDATE = "不支持跨分仓修改交易";
    public static final String MESSAGE_INDEX_NOT_TRADABLE = "指数不能作为交易标的";
    public static final String MESSAGE_PORTFOLIO_NOT_FOUND = "组合不存在或已归档";
    public static final String MESSAGE_DATE_FORMAT = "日期格式应为 yyyy-MM-dd";

    public static final int BATCH_MAX_ITEMS = 100;
    public static final int BATCH_LOOKBACK_TRADING_DAYS = 30;

    public static final String DEFAULT_VISIBILITY = "private";
    public static final String DEFAULT_STATUS = "active";
    public static final String DEFAULT_TIMEZONE = "Asia/Shanghai";
    public static final String DEFAULT_PORTFOLIO_TYPE = "REAL";
    public static final String DEFAULT_BASE_CURRENCY = "CNY";

    public static final int DEFAULT_PAGE = 1;
    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;
}
