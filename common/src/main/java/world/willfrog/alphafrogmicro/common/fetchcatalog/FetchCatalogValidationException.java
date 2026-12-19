package world.willfrog.alphafrogmicro.common.fetchcatalog;

/**
 * Fetch Catalog 参数定义校验失败异常（阻塞服务启动的坏定义）。
 * <p>
 * <b>负责人 2026-12-19 裁定</b>：只有一种「坏定义」会抛出本异常阻止启动——
 * 同一参数既标 {@code fixed=true} 又出现在 {@code requiredParams} 中
 * （{@code requiredParams} 先按分组名规则展开并去重，再逐个检查对应 {@code ParamDef}）。
 * 由 {@link FetchCatalogConfigLoader#validateConfig(String, FetchDataTypeConfig)}
 * 在严格模式下抛出，用于阻止服务启动，避免预览、创建、执行三处拿到互相矛盾的定义。
 * </p>
 * <p>
 * 其余定义问题（{@code min > max}、默认值不满足约束、引用不存在、subType 重复、
 * required/optional 交集、{@code fixed=true} 出现在 optionalParams、expandParam 悬空等）
 * 只由加载器逐条打印 {@code log.warn}，<b>不抛本异常、不阻止启动</b>。
 * 单个目录文件读取失败仍保持原有行为：记 error 日志并继续加载其余文件。
 * </p>
 * <p>
 * 继承 {@link IllegalStateException}（运行时异常，不需要调用方显式声明），
 * 同时 {@link FetchCatalogConfigLoader#load()} 会直接向上抛出本异常，不把它当作
 * 「单个文件读取失败」吞掉。
 * </p>
 */
public class FetchCatalogValidationException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public FetchCatalogValidationException(String message) {
        super(message);
    }

    public FetchCatalogValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
