package world.willfrog.agentlangchain.extension;

/**
 * 结果接收方这一轮对一条成员的处置结论。
 *
 * <p>结论只回答「这一轮接不接它的结果」与「接下来按什么收尾」，真正的收尾仍然走原来那条
 * 「先问沙箱、再结算、再写终态」的正常路：被拒绝的成员也要先把名额与用量收干净，绕开真实终态
 * 收尾会让已经派发的名额永远还不回去。</p>
 *
 * @param kind                    处置种类
 * @param holdPushed              种类为 {@link Kind#HOLD} 时，这次压住是否真的把下次查询时间推后了
 * @param refusalCode             种类为 {@link Kind#REFUSE} 时，按失败收尾写入的错误码
 * @param refusalDetail           种类为 {@link Kind#REFUSE} 时，按失败收尾写入的说明
 * @param designatedFailureCode   点名按失败收尾时的错误码；没有点名为 null
 * @param designatedFailureDetail 点名按失败收尾时的说明；没有点名为 null
 */
public record ReleaseDecision(Kind kind,
                              boolean holdPushed,
                              String refusalCode,
                              String refusalDetail,
                              String designatedFailureCode,
                              String designatedFailureDetail) {

    /** 这一轮的处置种类。 */
    public enum Kind {
        /** 照常接结果。 */
        PROCEED,
        /** 这一轮不去接它的结果，成员保持执行中。 */
        HOLD,
        /** 压过超时放行时限还没人放行，照常接结果，读数里单独记一笔。 */
        PROCEED_HOLD_TIMEOUT,
        /** 照常接结果，但按策略给的原因收成失败。 */
        REFUSE
    }

    public ReleaseDecision {
        if (kind == null) {
            throw new IllegalArgumentException("放行策略的处置结论必须带种类");
        }
    }

    /** 照常接结果；{@code designatedFailureDetail} 非空表示这条成员被点名按失败收尾。 */
    public static ReleaseDecision proceed(String designatedFailureCode, String designatedFailureDetail) {
        return new ReleaseDecision(Kind.PROCEED, false, null, null,
                designatedFailureCode, designatedFailureDetail);
    }

    /** 压住这一条成员；{@code pushed} 表示这次是否真的推后了下次查询时间。 */
    public static ReleaseDecision hold(boolean pushed) {
        return new ReleaseDecision(Kind.HOLD, pushed, null, null, null, null);
    }

    /** 压过超时放行时限，照常接结果。 */
    public static ReleaseDecision releasedOnHoldTimeout() {
        return new ReleaseDecision(Kind.PROCEED_HOLD_TIMEOUT, false, null, null, null, null);
    }

    /** 照常接结果，但按给定的错误码与说明收成失败。 */
    public static ReleaseDecision refuse(String code, String detail) {
        return new ReleaseDecision(Kind.REFUSE, false, code, detail, null, null);
    }

    public boolean hold() {
        return kind == Kind.HOLD;
    }

    public boolean refused() {
        return kind == Kind.REFUSE;
    }

    public boolean holdTimeoutReleased() {
        return kind == Kind.PROCEED_HOLD_TIMEOUT;
    }

    public boolean designatedFailure() {
        return designatedFailureDetail != null;
    }
}
