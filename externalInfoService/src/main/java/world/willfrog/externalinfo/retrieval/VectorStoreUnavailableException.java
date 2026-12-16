package world.willfrog.externalinfo.retrieval;

/**
 * 向量库不可用时抛出：无法连接、建集合失败或仍处于建集合失败后的 30 秒冷却期。
 *
 * <p>由 {@link QdrantClientProvider#get()} 抛出，调用方统一按
 * {@code VECTOR_STORE_UNAVAILABLE} 对外返回。</p>
 */
public class VectorStoreUnavailableException extends RuntimeException {

    public VectorStoreUnavailableException(String message) {
        super(message);
    }

    public VectorStoreUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
