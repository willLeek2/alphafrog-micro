package world.willfrog.alphafrogmicro.frontend.config;

import world.willfrog.alphafrogmicro.common.lane.LaneContext;

/**
 * 网站进程注册 Dubbo 提供者时使用的静态标签。
 *
 * <p>先去掉首尾空白，再交给 {@link LaneContext#toOfficialDubboTag(String)}。
 * 空白、{@code main-beta} 和 {@code stable} 得到空结果，调用方不写标签。</p>
 */
public final class FrontendDubboProviderTag {

    public static final String PROPERTY = "dubbo.provider.tag";

    private FrontendDubboProviderTag() {
    }

    public static String officialTag(String trafficScopeId) {
        if (trafficScopeId == null) {
            return null;
        }
        return LaneContext.toOfficialDubboTag(trafficScopeId.trim());
    }
}
