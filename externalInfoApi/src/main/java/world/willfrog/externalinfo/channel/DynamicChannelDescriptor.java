package world.willfrog.externalinfo.channel;

import java.util.List;

/**
 * 动态渠道描述：搜索后端、知识库文档类型以及后续扩展数据源都用这一份结构描述。
 *
 * @param channelId             来源唯一标识，例如 external_info、announcement、research_report
 * @param channelFamily         渠道大类
 * @param scopeType             范围类型
 * @param name                  展示名称
 * @param desc                  来源说明
 * @param available             是否可用（配置开关、密钥或索引状态的实时结果）
 * @param creditHint            搜索积分提示文案
 * @param requiredPermissionKey 对应角色能力权限字段或权限标识
 * @param cost                  单次检索参考积分
 * @param docTypes              对应的底层文档类型列表
 */
public record DynamicChannelDescriptor(
        String channelId,
        ChannelFamily channelFamily,
        ChannelScopeType scopeType,
        String name,
        String desc,
        boolean available,
        String creditHint,
        String requiredPermissionKey,
        int cost,
        List<String> docTypes
) {

    public DynamicChannelDescriptor {
        channelId = channelId == null ? "" : channelId;
        name = name == null ? "" : name;
        desc = desc == null ? "" : desc;
        creditHint = creditHint == null ? "" : creditHint;
        requiredPermissionKey = requiredPermissionKey == null ? "" : requiredPermissionKey;
        docTypes = docTypes == null ? List.of() : List.copyOf(docTypes);
        cost = Math.max(0, cost);
    }

    public boolean belongsTo(ChannelFamily family) {
        return channelFamily == family;
    }
}
