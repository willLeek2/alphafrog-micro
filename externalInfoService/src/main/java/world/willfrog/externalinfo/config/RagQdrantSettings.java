package world.willfrog.externalinfo.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.externalinfo.retrieval.RagEmbeddingLocalConfigLoader;
import world.willfrog.externalinfo.retrieval.RagEmbeddingProperties;

/**
 * 向量库地址、端口、集合名与维度的"当前设置"。
 *
 * <p>环境变量默认值来自 application.yml（{@code alphafrog.rag.qdrant.*}）；
 * 热配置 {@code rag-embedding.json} 里的 {@code qdrantHost} / {@code qdrantPort} /
 * {@code qdrantHttpPort} / {@code qdrantCollection} 非空（端口大于 0）时覆盖默认值。
 * {@link #current()} 每次即时计算，调用方拿到的对象不可变。</p>
 *
 * <p>维度只认一个来源：热配置的 {@code dimensions}（大于 0 时），否则
 * {@code alphafrog.rag.embedding.dimensions} 的默认值 1024。旧的写入端专用维度键
 * {@code alphafrog.rag.ingest.embedding-dim} 已废除，建集合与写入校验共用这里算出的维度。</p>
 */
@Slf4j
@Component
public class RagQdrantSettings {

    @Value("${alphafrog.rag.qdrant.host:shared-qdrant}")
    private String host;

    @Value("${alphafrog.rag.qdrant.port:6334}")
    private int port;

    @Value("${alphafrog.rag.qdrant.http-port:6333}")
    private int httpPort;

    @Value("${alphafrog.rag.qdrant.collection:alphafrog_rag}")
    private String collection;

    @Value("${alphafrog.rag.embedding.dimensions:1024}")
    private int defaultDimensions;

    @Autowired(required = false)
    private RagEmbeddingLocalConfigLoader localConfigLoader;

    /** 供测试与显式装配使用：不经过 Spring 字段注入，直接给定默认值，热配置覆盖器为空。 */
    public RagQdrantSettings(String host, int port, int httpPort, String collection, int defaultDimensions) {
        this.host = host;
        this.port = port;
        this.httpPort = httpPort;
        this.collection = collection;
        this.defaultDimensions = defaultDimensions;
    }

    public RagQdrantSettings() {
    }

    /** 调整默认值，供测试在进程内模拟热配置变化（生产路径的热更新走热配置加载器）。 */
    public synchronized void override(String host, int port, int httpPort, String collection,
                                      int defaultDimensions) {
        this.host = host;
        this.port = port;
        this.httpPort = httpPort;
        this.collection = collection;
        this.defaultDimensions = defaultDimensions;
    }

    /** 即时计算当前生效设置：热配置非空字段覆盖环境变量默认值。 */
    public synchronized Settings current() {
        RagEmbeddingProperties localCfg = localConfigLoader == null ? null : localConfigLoader.current().orElse(null);
        String effectiveHost = localCfg != null && notBlank(localCfg.getQdrantHost())
                ? localCfg.getQdrantHost().trim() : host;
        int effectivePort = localCfg != null && localCfg.getQdrantPort() > 0 ? localCfg.getQdrantPort() : port;
        int effectiveHttpPort = localCfg != null && localCfg.getQdrantHttpPort() > 0
                ? localCfg.getQdrantHttpPort() : httpPort;
        String effectiveCollection = localCfg != null && notBlank(localCfg.getQdrantCollection())
                ? localCfg.getQdrantCollection().trim() : collection;
        int effectiveDim = localCfg != null && localCfg.getDimensions() > 0
                ? localCfg.getDimensions() : (defaultDimensions > 0 ? defaultDimensions : 1024);
        return new Settings(effectiveHost, effectivePort, effectiveHttpPort, effectiveCollection, effectiveDim);
    }

    /** 不可变的当前设置。 */
    public record Settings(String host, int port, int httpPort, String collection, int embeddingDim) {
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
