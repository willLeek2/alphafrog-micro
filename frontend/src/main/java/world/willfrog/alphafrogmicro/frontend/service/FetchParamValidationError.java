package world.willfrog.alphafrogmicro.frontend.service;

/**
 * 一条参数定义校验错误。
 *
 * <p>code 取值为：
 * <ul>
 *   <li>{@code MISSING_REQUIRED_PARAM}：缺少必填参数</li>
 *   <li>{@code INVALID_PARAM}：类型/格式/范围/允许取值/互斥/依赖等不符合定义</li>
 *   <li>{@code UNKNOWN_TASK}：未知的任务名或子类型</li>
 * </ul>
 * path 指向请求体里的具体位置（如 {@code tasks[0].start_date}），message 里同时包含
 * 模板名（任务名 + 子类型）和参数名，方便调用方一次看全所有错误。</p>
 */
public record FetchParamValidationError(String path, String code, String message) {
}
