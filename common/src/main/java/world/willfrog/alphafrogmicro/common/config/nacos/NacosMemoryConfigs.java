package world.willfrog.alphafrogmicro.common.config.nacos;

import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 配置中心推送后的进程内原始字节快照。
 *
 * <p>由 {@link NacosMemoryConfigsAutoConfiguration} 注册为唯一 Bean。
 * 桥接器在解析成功后写入这里；各加载器按 dataId 读取，不再把磁盘文件当成生效来源。</p>
 */
public class NacosMemoryConfigs {

    private final ConcurrentHashMap<String, byte[]> payloads = new ConcurrentHashMap<>();

    public void put(String dataId, byte[] raw) {
        if (dataId == null || dataId.isBlank() || raw == null) {
            return;
        }
        payloads.put(dataId, Arrays.copyOf(raw, raw.length));
    }

    public Optional<byte[]> get(String dataId) {
        if (dataId == null || dataId.isBlank()) {
            return Optional.empty();
        }
        byte[] raw = payloads.get(dataId);
        if (raw == null) {
            return Optional.empty();
        }
        return Optional.of(Arrays.copyOf(raw, raw.length));
    }

    public void remove(String dataId) {
        if (dataId == null || dataId.isBlank()) {
            return;
        }
        payloads.remove(dataId);
    }
}
