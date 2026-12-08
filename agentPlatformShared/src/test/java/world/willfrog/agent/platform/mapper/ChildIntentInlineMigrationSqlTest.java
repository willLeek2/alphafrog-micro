package world.willfrog.agent.platform.mapper;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 子运行内联改造内联账本迁移与回退脚本的关键约束。
 *
 * <p>这三条都是真库上才会暴露的问题：回退时补回一条 026 已经删除的外键，会让回退后的旧代码
 * 在提交新建子运行意图时被拒；幂等索引少了分段或模型回合，会把两次不同的创建并成一次；
 * 升级脚本对必然存在的约束用 IF EXISTS，名字写错时会被静默跳过。</p>
 */
class ChildIntentInlineMigrationSqlTest {

    private static final String UPGRADE = MigrationStatements.read(
            "029_agent_run_child_intent_inline.sql");
    private static final String DOWNGRADE = readDowngrade();

    private static String readDowngrade() {
        Path upgrade = MigrationStatements.locate("029_agent_run_child_intent_inline.sql");
        Path downgrade = upgrade.getParent().getParent().getParent().getParent()
                .resolve("rollbacks/v1.5/029_agent_run_child_intent_inline_down.sql");
        return MigrationStatements.read(downgrade);
    }

    @Test
    void upgradeDropsOnlyConstraintsThatStillExist() {
        assertThat(UPGRADE).as("指向等待成员表的外键已由 026 删除，029 不再重复处理")
                .doesNotContain("agent_run_child_intent_member_fk");
        assertThat(UPGRADE).as("这两条约束由 018 必然建立，名字写错应当报错而不是静默跳过")
                .contains("DROP CONSTRAINT agent_run_child_intent_group_fk")
                .contains("DROP CONSTRAINT agent_run_child_intent_call_key")
                .doesNotContain("DROP CONSTRAINT IF EXISTS agent_run_child_intent_group_fk")
                .doesNotContain("DROP CONSTRAINT IF EXISTS agent_run_child_intent_call_key");
    }

    @Test
    void inlineIdempotencyKeyMatchesTheChildRunIdDerivation() {
        assertThat(UPGRADE).as("幂等索引必须包含计算时用到的分段与模型回合")
                .contains("segment_sequence, model_turn, tool_call_id")
                .contains("WHERE parent_wait_group_id IS NULL");
        assertThat(UPGRADE).as("工作项编号没有读者，列不再建立")
                .doesNotContain("work_item_id");
    }

    @Test
    void rollbackRestoresOnlyTheConstraintsThatExistedBeforeThisStep() {
        assertThat(DOWNGRADE).as("026 之后、029 之前的库里没有这条外键，补回来会让旧代码写入失败")
                .doesNotContain("agent_run_child_intent_member_fk")
                .doesNotContain("alphafrog_agent_run_wait_member");
        assertThat(DOWNGRADE).as("这两条约束是 029 删除的，回退要恢复")
                .contains("ADD CONSTRAINT agent_run_child_intent_call_key")
                .contains("ADD CONSTRAINT agent_run_child_intent_group_fk");
    }
}
