package world.willfrog.alphafrogmicro.domestic.fetch;

import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchErrorCategory;

/**
 * 本地参数校验失败（必填缺失、取值不合法、互斥/依赖不满足等）。
 * 归类到 MISSING_REQUIRED_PARAM 或 INVALID_PARAM，属于确定性错误，不自动重试。
 */
public class FetchTaskValidationException extends RuntimeException {

    private final FetchErrorCategory category;
    private final String paramName;

    public FetchTaskValidationException(FetchErrorCategory category, String paramName, String message) {
        super(message);
        this.category = category;
        this.paramName = paramName;
    }

    public FetchErrorCategory getCategory() {
        return category;
    }

    public String getParamName() {
        return paramName;
    }
}
