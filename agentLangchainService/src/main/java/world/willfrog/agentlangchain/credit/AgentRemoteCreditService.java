package world.willfrog.agentlangchain.credit;

import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.agent.idl.AgentCreditChangeResponse;
import world.willfrog.alphafrogmicro.agent.idl.DebitCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.SettleCreditsRequest;

/**
 * 预扣和结算。
 *
 * <p>判定顺序是参数、用户是否存在、同一种操作的成功记录、余额。
 * 成功之后才写防重复记录。失败不写，同一编号可以再执行。
 * 用户看到的剩余等于积分总额减去已完成运行的已用金额。
 * 预扣和结算改积分总额，已用金额保持不变。返回的剩余按这个公式重算。</p>
 */
@Service
@ConditionalOnExpression("${agent.langchain.provider.enabled:false}")
public class AgentRemoteCreditService {

    static final String OK = "OK";
    static final String INVALID_ARGUMENT = "INVALID_ARGUMENT";
    static final String USER_NOT_FOUND = "USER_NOT_FOUND";
    static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    static final String INSUFFICIENT_CREDITS = "INSUFFICIENT_CREDITS";

    static final String INVALID_MESSAGE = "参数不合法";
    static final String USER_NOT_FOUND_MESSAGE = "没有这个用户";
    static final String CONFLICT_MESSAGE = "防重复编号与已成功的记录不一致";
    static final String INSUFFICIENT_MESSAGE = "余额不足";

    private final RemoteCreditUserLookup users;
    private final RemoteCreditAccount account;

    public AgentRemoteCreditService(RemoteCreditUserLookup users, RemoteCreditAccount account) {
        this.users = users;
        this.account = account;
    }

    public AgentCreditChangeResponse debitCredits(DebitCreditsRequest request) {
        String userId = request.getUserId();
        String key = request.getIdempotencyKey();
        int amount = request.getAmount();
        if (isEmpty(userId) || isEmpty(key) || amount < 1) {
            return invalid(userId);
        }
        Optional<Long> user = users.findExistingUserId(userId);
        if (user.isEmpty()) {
            return userNotFound();
        }
        return from(account.commit(new RemoteCreditCommand(
                RemoteCreditCommand.DEBIT, user.get(), key, amount, 0, 0)));
    }

    public AgentCreditChangeResponse settleCredits(SettleCreditsRequest request) {
        String userId = request.getUserId();
        String key = request.getIdempotencyKey();
        int charged = request.getChargedAmount();
        int settled = request.getSettledAmount();
        if (isEmpty(userId) || isEmpty(key) || charged < 0 || settled < 0) {
            return invalid(userId);
        }
        Optional<Long> user = users.findExistingUserId(userId);
        if (user.isEmpty()) {
            return userNotFound();
        }
        return from(account.commit(new RemoteCreditCommand(
                RemoteCreditCommand.SETTLE, user.get(), key, 0, charged, settled)));
    }

    private AgentCreditChangeResponse invalid(String userId) {
        if (isEmpty(userId)) {
            return failure(INVALID_ARGUMENT, INVALID_MESSAGE, 0);
        }
        Optional<Long> user = users.findExistingUserId(userId);
        int remaining = user.map(account::readRemaining).orElse(0);
        return failure(INVALID_ARGUMENT, INVALID_MESSAGE, remaining);
    }

    private static AgentCreditChangeResponse from(RemoteCreditResult result) {
        return switch (result.kind()) {
            case APPLIED, REPLAY -> success(result.remaining());
            case CONFLICT -> failure(IDEMPOTENCY_CONFLICT, CONFLICT_MESSAGE, result.remaining());
            case INSUFFICIENT -> failure(INSUFFICIENT_CREDITS, INSUFFICIENT_MESSAGE, result.remaining());
            case UNREPRESENTABLE -> failure(INVALID_ARGUMENT, INVALID_MESSAGE, result.remaining());
            case NOT_FOUND -> userNotFound();
        };
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static AgentCreditChangeResponse userNotFound() {
        return failure(USER_NOT_FOUND, USER_NOT_FOUND_MESSAGE, 0);
    }

    private static AgentCreditChangeResponse success(int remaining) {
        return response(true, OK, "", remaining);
    }

    private static AgentCreditChangeResponse failure(String code, String message, int remaining) {
        return response(false, code, message, remaining);
    }

    private static AgentCreditChangeResponse response(boolean success, String code, String message, int remaining) {
        return AgentCreditChangeResponse.newBuilder()
                .setSuccess(success)
                .setErrorCode(code)
                .setMessage(message)
                .setRemainingCredits(remaining)
                .build();
    }
}
