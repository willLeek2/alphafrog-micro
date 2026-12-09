package world.willfrog.alphafrogmicro.common.config.nacos;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/** 进程内 Nacos 配置正文，按 dataId 保存原始字节。 */
public final class NacosMemoryConfigs {
    private static final ConcurrentHashMap<String, byte[]> DATA = new ConcurrentHashMap<>();

    private NacosMemoryConfigs() {
    }

    public static void put(String dataId, byte[] bytes) {
        if (dataId == null || dataId.isBlank()) {
            return;
        }
        if (bytes == null) {
            DATA.remove(dataId);
            return;
        }
        DATA.put(dataId, Arrays.copyOf(bytes, bytes.length));
    }

    public static byte[] get(String dataId) {
        if (dataId == null || dataId.isBlank()) {
            return null;
        }
        byte[] bytes = DATA.get(dataId);
        return bytes == null ? null : Arrays.copyOf(bytes, bytes.length);
    }
}
