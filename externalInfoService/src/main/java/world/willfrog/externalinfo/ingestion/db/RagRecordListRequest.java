package world.willfrog.externalinfo.ingestion.db;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * RAG 待处理记录查询请求体。
 *
 * <p>对应 fetch_scripts/rag_ingestion 侧 DbClient.get_unprocessed_announcements /
 * get_unprocessed_reports 的所有过滤条件。
 *
 * <p>tsCode 字段支持两种形态：
 * <ul>
 *   <li>{@code null}：不过滤</li>
 *   <li>{@code String}：单个 ts_code 精确匹配</li>
 *   <li>{@code List<String>}：多个 ts_code IN 列表</li>
 * </ul>
 * 按指数成分股筛选（type=select）要在网关先展开成代码列表再传，本服务不再接收。</p>
 */
@Data
public class RagRecordListRequest {

    /** 文档类型："announcement" | "research_report" */
    private String docType;

    /**
     * 查询阶段，供补偿扫描使用：
     * <ul>
     *   <li>空或 "pending"：尚未上传原文（vectorized = FALSE AND oss_url IS NULL）</li>
     *   <li>"uploaded"：已上传原文但未完成向量化（vectorized = FALSE AND oss_url IS NOT NULL）</li>
     * </ul>
     */
    private String stage;

    /** 单次最多返回条数，默认 50 */
    private Integer limit = 50;

    /** SQL OFFSET，默认 0 */
    private Integer offset = 0;

    /** 起始日期（YYYYMMDD 字符串），与 docType 配合映射到 ann_date / trade_date */
    private String dateFrom;

    /** 截止日期（YYYYMMDD 字符串，含当天），同上 */
    private String dateTo;

    /**
     * ts_code 过滤，支持 str / list / Map{type,conditions} / null。
     * Jackson 反序列化为 Object，具体形态由 service 层判定。
     */
    private Object tsCode;

    /**
     * title LIKE 模糊匹配模式列表（OR 关系）。
     * 列表为空或 null 时不应用此过滤。
     * 与 titleMatch 互斥。
     */
    private List<String> titlePatterns;

    /**
     * 结构化 title 匹配配置。
     *
     * <p>当前仅支持:
     * <pre>
     * {
     *   "mode": "contains",
     *   "includeMode": "any" | "all",
     *   "include": ["年度报告"],
     *   "exclude": ["摘要"]
     * }
     * </pre>
     *
     * <p>include 生成 LIKE 条件；exclude 生成 NOT LIKE 条件。
     * 与 titlePatterns 互斥。
     */
    private Map<String, Object> titleMatch;
}
