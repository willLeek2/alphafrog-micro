package world.willfrog.externalinfo.channel;

/**
 * 数据来源的大类。后续接入新数据源时按大类实现提供者即可。
 */
public enum ChannelFamily {
    /** 网页搜索渠道 */
    WEB_SEARCH,
    /** 内置知识库文档类型 */
    KNOWLEDGE_BASE,
    /** 行情数据源 */
    MARKET_FEED,
    /** 自定义三方数据源 */
    CUSTOM_PROVIDER;

    public static ChannelFamily fromWire(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase();
        for (ChannelFamily family : values()) {
            if (family.name().equals(normalized)) {
                return family;
            }
        }
        return null;
    }
}
