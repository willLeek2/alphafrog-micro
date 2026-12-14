package world.willfrog.agent.platform.capability;

import java.util.Locale;

/**
 * 运行过程明细的四个公开档位。档位只影响对外查询和实时推送裁剪，不改变服务端保存的完整轨迹。
 */
public enum ObservabilityTier {
    BASIC,
    STANDARD,
    EXTENDED,
    ADMIN;

    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static ObservabilityTier fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            return BASIC;
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "standard" -> STANDARD;
            case "extended" -> EXTENDED;
            case "admin" -> ADMIN;
            default -> BASIC;
        };
    }

    public boolean atLeast(ObservabilityTier other) {
        return ordinal() >= other.ordinal();
    }
}
