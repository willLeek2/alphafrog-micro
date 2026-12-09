package world.willfrog.agentlangchain.credit;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 已用金额与 {@code AgentRunMapper.sumCompletedCreditsByUser} 相同，统计已完成运行，不在这里插入消耗。
 * 总额更新写在 {@code alphafrog_user.credit} 上。条件不成立时更新 0 行，总额保持原值。
 */
@Mapper
public interface RemoteCreditMapper {

    String COMPLETED_USED = """
            SELECT COALESCE(SUM(
                       CASE
                           WHEN (e.payload_json ->> 'totalCreditsConsumed') ~ '^[0-9]+$'
                               THEN (e.payload_json ->> 'totalCreditsConsumed')::int
                           WHEN (e.payload_json ->> 'total_credits_consumed') ~ '^[0-9]+$'
                               THEN (e.payload_json ->> 'total_credits_consumed')::int
                           ELSE 0
                       END
                   ), 0)
            FROM alphafrog_agent_run_event e
                     JOIN alphafrog_agent_run r ON r.id = e.run_id
            WHERE r.user_id = #{userIdText}
              AND e.event_type = 'WORKFLOW_COMPLETED'
            """;

    @Select(COMPLETED_USED)
    long sumCompletedCredits(@Param("userIdText") String userIdText);

    @Update("""
            UPDATE alphafrog_user
            SET credit = COALESCE(credit, 0) + (#{newCredit} - trunc(COALESCE(credit, 0)))
            WHERE user_id = #{userId}
              AND trunc(COALESCE(credit, 0)) = #{expectedCredit}
              AND trunc(COALESCE(credit, 0)) >= 0
              AND #{newCredit} >= 0
              AND (
            """ + COMPLETED_USED + """
              ) = #{expectedUsed}
            """)
    int adjustCredit(@Param("userId") long userId,
                     @Param("newCredit") int newCredit,
                     @Param("expectedCredit") int expectedCredit,
                     @Param("expectedUsed") int expectedUsed,
                     @Param("userIdText") String userIdText);

    @Select("""
            SELECT operation,
                   idempotency_key AS idempotencyKey,
                   user_id AS userId,
                   debit_amount AS debitAmount,
                   charged_amount AS chargedAmount,
                   settled_amount AS settledAmount,
                   remaining_credits AS remainingCredits
            FROM alphafrog_agent_remote_credit_receipt
            WHERE operation = #{operation} AND idempotency_key = #{idempotencyKey}
            """)
    RemoteCreditReceiptRow findReceipt(@Param("operation") String operation,
                                       @Param("idempotencyKey") String idempotencyKey);

    @Insert("""
            INSERT INTO alphafrog_agent_remote_credit_receipt (
                operation, idempotency_key, user_id, debit_amount, charged_amount, settled_amount, remaining_credits
            ) VALUES (
                #{operation}, #{idempotencyKey}, #{userId},
                #{debitAmount,jdbcType=INTEGER},
                #{chargedAmount,jdbcType=INTEGER},
                #{settledAmount,jdbcType=INTEGER},
                #{remainingCredits}
            )
            """)
    int insertReceipt(RemoteCreditReceiptRow row);
}
