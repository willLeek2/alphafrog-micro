package world.willfrog.externalinfo.channel;

import java.util.List;

/**
 * 可插拔的数据来源提供者。每个外部数据源类别实现一个 Spring 组件，
 * 由 {@link ChannelCatalogRegistry} 统一收集汇总。
 */
public interface InformationChannelProvider {

    /** 返回所属渠道大类。 */
    ChannelFamily family();

    /** 判断当前配置是否启用该提供者。 */
    boolean isEnabledByConfig();

    /** 实时探测并返回该提供者能提供的渠道描述（含不可用条目）。 */
    List<DynamicChannelDescriptor> discoverChannels();

    /** 按统一查询请求执行具体查询。 */
    ChannelQueryResult execute(ChannelQueryRequest request);
}
