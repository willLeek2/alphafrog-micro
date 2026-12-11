package world.willfrog.alphafrogmicro.common.racing;

import java.util.Objects;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.error.RacingFailure;
import world.willfrog.alphafrogmicro.common.racing.input.ModelInputStore;
import world.willfrog.racing.idl.RuntimeCallContext;

/**
 * 绑定已经确认的根归属。发送路径不再调用实验平台 {@code StoreModelInput}。
 */
public final class RacingInputClient {
    public RacingInputClient(RacingTransport transport) {
        Objects.requireNonNull(transport, "transport");
    }

    /** 校验公共准备已经确认的根归属，返回不发远程调用的本地确认。 */
    public ModelInputStore boundTo(RuntimeCallContext confirmedContext) {
        if (confirmedContext == null || !confirmedContext.hasRoot() || !confirmedContext.hasTarget()
                || confirmedContext.getRoot().getRootId().isBlank()
                || confirmedContext.getTarget().getTargetScopeInstanceId().isBlank()) {
            throw blocked(ModelSendBlocked.MODEL_INPUT_UNCONFIRMED);
        }
        return attempt -> {
            if (attempt == null) {
                throw blocked(ModelSendBlocked.MODEL_INPUT_UNCONFIRMED);
            }
            return new ModelInputStore.Confirmation(
                    attempt.attemptId().toString(),
                    attempt.attemptId(),
                    attempt.sha256(),
                    attempt.utf8Length());
        };
    }

    private static ModelSendBlockedException blocked(String code) {
        String stableCode = ModelSendBlocked.MODEL_INPUT_UNCONFIRMED.equals(code)
                ? code : ModelSendBlocked.MODEL_INPUT_UNCONFIRMED;
        return new ModelSendBlockedException(stableCode, "完整模型输入保存尚未确认", RacingFailure.none());
    }
}
