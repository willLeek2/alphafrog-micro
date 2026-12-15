package world.willfrog.externalinfo.channel;

/**
 * 渠道标识表示的范围类型。
 */
public enum ChannelScopeType {
    /** 搜索后端渠道，例如 external_info */
    BACKEND_CHANNEL("backend_channel"),
    /** 市场范围，例如 ah_market */
    MARKET_SCOPE("market_scope"),
    /** 知识库文档类型，例如 announcement、research_report */
    DOC_TYPE("doc_type");

    private final String wireValue;

    ChannelScopeType(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static ChannelScopeType fromWire(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toLowerCase();
        for (ChannelScopeType type : values()) {
            if (type.wireValue.equals(normalized) || type.name().equalsIgnoreCase(normalized)) {
                return type;
            }
        }
        return null;
    }
}
