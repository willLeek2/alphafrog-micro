package world.willfrog.agentlangchain.credit;

import java.math.BigDecimal;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;

/**
 * 用数据库短事务保存预扣和结算。
 *
 * <p>先锁用户行，再按积分总额减去已完成运行的已用金额计算剩余。
 * 总额需要变化时，条件更新 {@code alphafrog_user.credit}。更新 0 行就不写成功记录。
 * 这里不插入新的运行消耗。成功记录和总额变化在同一个事务里提交。
 * 成功记录的主键冲突会回滚本次总额变化，然后另起事务读取已经提交的记录。</p>
 */
@Slf4j
@Service
@ConditionalOnExpression("${agent.langchain.provider.enabled:false}")
public class JdbcRemoteCreditAccount implements RemoteCreditAccount {

    private final TransactionTemplate transactionTemplate;
    private final UserDao userDao;
    private final RemoteCreditMapper mapper;

    public JdbcRemoteCreditAccount(PlatformTransactionManager transactionManager,
                                   UserDao userDao,
                                   RemoteCreditMapper mapper) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.userDao = userDao;
        this.mapper = mapper;
    }

    @Override
    public int readRemaining(long userId) {
        User user = userDao.getUserById(userId);
        if (user == null) {
            return 0;
        }
        return VisibleCredit.remaining(user.getCredit(), usedCredits(userId));
    }

    @Override
    public RemoteCreditResult commit(RemoteCreditCommand command) {
        try {
            return transactionTemplate.execute(status -> writeOnce(command));
        } catch (RuntimeException ex) {
            if (!RemoteCreditUniqueViolation.isReceiptConflict(ex)) {
                throw ex;
            }
            log.warn("预扣或结算的成功记录发生并发冲突，本次总额变化已回滚: operation={} userId={}",
                    command.operation(), command.userId());
            return transactionTemplate.execute(status -> readWinner(command));
        }
    }

    private RemoteCreditResult writeOnce(RemoteCreditCommand command) {
        for (int attempt = 0; attempt < 2; attempt++) {
            User locked = userDao.getUserByIdForUpdate(command.userId());
            if (locked == null) {
                return new RemoteCreditResult(RemoteCreditResult.Kind.NOT_FOUND, 0);
            }
            RemoteCreditCommit.Snapshot snapshot = load(locked.getCredit(), command);
            RemoteCreditCommit.Plan plan = RemoteCreditCommit.plan(snapshot, command);
            if (!plan.insertReceipt()) {
                return RemoteCreditResult.of(plan);
            }
            if (plan.adjustCredit()) {
                int updated = mapper.adjustCredit(
                        command.userId(),
                        plan.newCredit(),
                        snapshot.credit(),
                        Math.max(0, snapshot.used()),
                        Long.toString(command.userId()));
                if (updated != 1) {
                    continue;
                }
            }
            int inserted = mapper.insertReceipt(toRow(plan.receipt()));
            if (inserted != 1) {
                throw new IllegalStateException("成功记录没有写入");
            }
            return RemoteCreditResult.of(plan);
        }
        throw new IllegalStateException("总额没有按剩余公式更新");
    }

    private RemoteCreditResult readWinner(RemoteCreditCommand command) {
        User user = userDao.getUserById(command.userId());
        if (user == null) {
            return new RemoteCreditResult(RemoteCreditResult.Kind.NOT_FOUND, 0);
        }
        RemoteCreditCommit.Plan plan = RemoteCreditCommit.plan(load(user.getCredit(), command), command);
        if (plan.insertReceipt()) {
            throw new IllegalStateException("唯一约束冲突之后没有读到已成功的记录");
        }
        return RemoteCreditResult.of(plan);
    }

    private RemoteCreditCommit.Snapshot load(BigDecimal credit, RemoteCreditCommand command) {
        long rawUsed = mapper.sumCompletedCredits(Long.toString(command.userId()));
        boolean usedFits = rawUsed >= 0 && rawUsed <= Integer.MAX_VALUE;
        int used = usedFits ? (int) rawUsed : Integer.MAX_VALUE;
        boolean creditFits = VisibleCredit.truncationFits(credit);
        int creditInt = creditFits ? VisibleCredit.truncatedInt(credit) : VisibleCredit.total(credit);
        RemoteCreditReceiptRow row = mapper.findReceipt(command.operation(), command.idempotencyKey());
        return new RemoteCreditCommit.Snapshot(
                creditInt,
                used,
                creditFits && usedFits,
                toReceipt(row));
    }

    private int usedCredits(long userId) {
        long rawUsed = mapper.sumCompletedCredits(Long.toString(userId));
        if (rawUsed < 0 || rawUsed > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) rawUsed;
    }

    private static RemoteCreditCommit.Receipt toReceipt(RemoteCreditReceiptRow row) {
        if (row == null) {
            return null;
        }
        return new RemoteCreditCommit.Receipt(
                row.getOperation(),
                row.getIdempotencyKey(),
                row.getUserId(),
                row.getDebitAmount(),
                row.getChargedAmount(),
                row.getSettledAmount(),
                row.getRemainingCredits());
    }

    private static RemoteCreditReceiptRow toRow(RemoteCreditCommit.Receipt receipt) {
        RemoteCreditReceiptRow row = new RemoteCreditReceiptRow();
        row.setOperation(receipt.operation());
        row.setIdempotencyKey(receipt.idempotencyKey());
        row.setUserId(receipt.userId());
        row.setDebitAmount(receipt.debitAmount());
        row.setChargedAmount(receipt.chargedAmount());
        row.setSettledAmount(receipt.settledAmount());
        row.setRemainingCredits(receipt.remainingCredits());
        return row;
    }
}
