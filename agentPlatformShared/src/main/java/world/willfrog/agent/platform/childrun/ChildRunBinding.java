package world.willfrog.agent.platform.childrun;

/**
 * 一条「父工具成员 → 子 Run 控制编号」的绑定。
 *
 * <p>生产源码里的中立记录：父请求上下文里可以带若干条这样的绑定，为指定的子 Run 挂上一条控制行。
 * 普通请求解析出的列表为空。</p>
 *
 * @param member    父工具成员的七字段身份
 * @param controlId 绑定的验收控制记录编号
 */
public record ChildRunBinding(ChildRunMemberIdentity member, String controlId) {

    public ChildRunBinding {
        if (member == null) {
            throw new IllegalArgumentException("子 Run 控制绑定必须带父工具成员身份");
        }
        if (controlId == null || controlId.isBlank()) {
            throw new IllegalArgumentException("子 Run 控制绑定必须带控制编号");
        }
    }
}
