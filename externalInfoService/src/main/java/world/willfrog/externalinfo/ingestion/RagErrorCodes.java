package world.willfrog.externalinfo.ingestion;

/**
 * 知识库写入、检索、读原文共用的固定错误码。
 *
 * <p>检索响应的 {@code error_code}、入库与读原文响应的 {@code error_code}
 * 都从这一张小表取值，调用方按固定字符串判断故障类型。</p>
 */
public final class RagErrorCodes {

    /** 知识库完全关闭（总开关关闭且白名单为空）。 */
    public static final String RAG_FEATURE_DISABLED = "RAG_FEATURE_DISABLED";

    /** 向量化服务调用失败。 */
    public static final String EMBEDDING_UNAVAILABLE = "EMBEDDING_UNAVAILABLE";

    /** 向量库无法连接、超时、返回非 2xx 或处于建集合失败冷却期。 */
    public static final String VECTOR_STORE_UNAVAILABLE = "VECTOR_STORE_UNAVAILABLE";

    /** 实际写入点数少于切片数。 */
    public static final String VECTOR_STORE_WRITE_INCOMPLETE = "VECTOR_STORE_WRITE_INCOMPLETE";

    /** 切片向量长度与集合维度不一致，或切片根本没有向量。 */
    public static final String EMBEDDING_DIM_MISMATCH = "EMBEDDING_DIM_MISMATCH";

    /** 读原文时对象不存在。 */
    public static final String DOCUMENT_NOT_FOUND = "DOCUMENT_NOT_FOUND";

    /** 请求本身不合法（参数缺失、路径越权、无切片等）。 */
    public static final String INVALID_REQUEST = "INVALID_REQUEST";

    /** 其他未分类错误。 */
    public static final String INTERNAL = "INTERNAL";

    private RagErrorCodes() {
    }
}
