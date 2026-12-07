package world.willfrog.agentlangchain.extension;

/**
 * 一条等待成员当场得到结果时，放行策略要不要改写它的成败。
 *
 * <p>两种改写：点名按失败收尾（工具真的成功了也记成失败），以及「点名的动作没有落到成员身上」
 * （规则要求压住或等兄弟成员，但这条成员当场出结果、或者被额度与控制信号中止，没有可等的对象）。
 * 两条都只在成员终态真的落库之后才算生效，所以记录动作的调用与写入分开。</p>
 *
 * @param designatedFailureCode   点名按失败收尾的错误码；没有点名为 null
 * @param designatedFailureDetail 点名按失败收尾的说明；没有点名为 null
 * @param notAppliedCode          点名动作没有生效时的错误码；没有点名为 null
 * @param notAppliedDetail        点名动作没有生效时的说明；没有点名为 null
 */
public record ImmediateOutcome(String designatedFailureCode,
                               String designatedFailureDetail,
                               String notAppliedCode,
                               String notAppliedDetail) {

    /** 不改写：这条成员没有被任何规则点名。 */
    public static ImmediateOutcome none() {
        return new ImmediateOutcome(null, null, null, null);
    }

    public boolean designatedFailure() {
        return designatedFailureDetail != null;
    }

    public boolean actionNotApplied() {
        return notAppliedDetail != null;
    }
}
