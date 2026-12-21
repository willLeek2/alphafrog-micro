package world.willfrog.externalinfo.channel;

/**
 * 渠道提供者执行查询后的统一结果。
 * payload 可以是搜索结果对象；失败时携带错误码与错误说明。
 */
public record ChannelQueryResult(boolean ok, String errorCode, String errorMessage, Object payload) {

    public ChannelQueryResult {
        errorCode = errorCode == null ? "" : errorCode;
        errorMessage = errorMessage == null ? "" : errorMessage;
    }

    public static ChannelQueryResult success(Object payload) {
        return new ChannelQueryResult(true, "", "", payload);
    }

    public static ChannelQueryResult failure(String errorCode, String errorMessage) {
        return new ChannelQueryResult(false, errorCode, errorMessage, null);
    }
}
