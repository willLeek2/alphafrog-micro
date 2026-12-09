package world.willfrog.agent.platform.mapper;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 阶段三真库用例实际应用的迁移脚本计划。
 *
 * <p>真库用例的升级路径分三段：先走真实升级链到 025（init 建表脚本加上 upgrades 里排到 025
 * 的全部 SQL），再把 007…021 与 027 整份重跑两遍验证脚本可重复执行（027 是删掉已无查询使用的
 * 接收事实修补索引，{@code DROP INDEX IF EXISTS} 可重复执行；010 会在同一轮里把索引建回来，
 * 所以 027 排在清单末尾），最后把 026 异步任务表迁移、028 子运行意图泳道列、029 内联账本
 * 与 030 调度容量泳道列整份执行一次（它们带一次性搬运行、回填或列宽调整，不能重跑）。把这份计划集中一处，真库用例和不需要数据库的单测读的是同一
 * 份事实——手写清单漏掉 022–025 这类脚本时，单测会先红，不会等到真库上才报「列不存在」。</p>
 *
 * <p>排序规则以 {@code migrate/migrate.py} 为准：版本目录按目录名字典序
 * （{@code plan_current} 里的 {@code sorted(..., key=lambda d: d.name)}），目录内文件按文件名
 * 排序。migrate.py 还会执行 {@code .py} 配置检查脚本；本用例只执行 SQL（切句与执行器只认 SQL），
 * 所以覆盖范围只核对 {@code .sql}。</p>
 */
public final class Stage3MigrationPlan {

    /**
     * 真实升级链走到这一份（含）：链里同时有 024 的删除意图列与 025 的工作区保留两列，
     * 产品映射语句已经按这三列取数。
     */
    public static final String CHAIN_LAST_SCRIPT = "025_agent_run_workspace_retention.sql";

    /** 异步任务表迁移：整份执行一次，不参与上面的两遍重跑。 */
    public static final String ASYNC_TASK_SCRIPT = "026_agent_async_tool_task.sql";

    /** 子运行意图表新增父泳道列：在 026 之后整份执行一次。 */
    public static final String CHILD_INTENT_LANE_SCRIPT = "028_agent_run_child_intent_lane_tag.sql";

    /** 子运行内联改造子运行改为父分段事务内创建：补内联账本四列与幂等索引，整份执行一次。 */
    public static final String CHILD_INTENT_INLINE_SCRIPT = "029_agent_run_child_intent_inline.sql";

    /** 此前改造调度容量按泳道分开：放宽作用域键并增加 last_flip 列，整份执行一次。 */
    public static final String SCHEDULER_CAPACITY_LANE_SCRIPT =
            "030_agent_run_scheduler_capacity_lane.sql";

    /** 本次改造下线第一版业务存储与运行表锚点列，整份执行一次，不设下行重建。 */
    public static final String OLD_STORAGE_CLEANUP_SCRIPT =
            "031_agent_run_old_storage_cleanup.sql";

    /** 本次改造下线 7 张测试控制表，整份执行一次。 */
    public static final String TEST_CONTROL_TABLES_CLEANUP_SCRIPT =
            "032_agent_run_test_control_tables_cleanup.sql";

    /** 032 的下行重建空表脚本：不在自动迁移序列里，只由操作者用 psql 显式执行。 */
    public static final String TEST_CONTROL_TABLES_CLEANUP_DOWNGRADE_SCRIPT =
            "032_agent_run_test_control_tables_cleanup_down.sql";

    /** 沙箱收割产物元数据表：IF NOT EXISTS，整份执行一次。 */
    public static final String RUN_ARTIFACT_SCRIPT = "033_agent_run_artifact.sql";



    /**
     * 在升级链里已经跑过一遍、之后还要整份重跑两遍的脚本（007…021），以及 027 删索引脚本。
     *
     * <p>重跑本身量的是「脚本可以重复执行」；把它们列在这里而不是由真库用例手写，是为了让
     * 覆盖范围有一份可被单测核对的出处。</p>
     */
    private static final List<String> RERUN_TWICE_SCRIPTS = List.of(
            "007_agent_run_dag_wait_group.sql",
            "008_agent_run_wait_member_dispatch_proof.sql",
            "009_agent_run_recovery_consumed_by_check.sql",
            "010_agent_run_event_received_repair_index.sql",
            "011_agent_run_service_lease.sql",
            "012_agent_run_coordination_shared_candidate.sql",
            "013_agent_run_recovery_notification_close.sql",
            "014_agent_run_acceptance_fixture.sql",
            "015_agent_run_release_point.sql",
            "016_agent_run_acceptance_fixture_call.sql",
            "017_agent_run_acceptance_fixture_policy.sql",
            "018_agent_run_child_intent.sql",
            "019_agent_run_tree_budget.sql",
            "020_agent_run_wait_member_stop.sql",
            "021_agent_run_tree_activity_gate.sql",
            "027_drop_agent_run_event_received_repair_index.sql");

    private Stage3MigrationPlan() {
    }

    /** 需要整份重跑两遍的脚本名，顺序固定。 */
    public static List<String> rerunTwiceScripts() {
        return RERUN_TWICE_SCRIPTS;
    }

    /**
     * 升级链之后整份执行一次的脚本，按应用顺序排列。
     *
     * <p>从 025 之后取到 033（含）：以后中间插入的新迁移（例如中间插入的 027）会自动进入候选
     * 清单，真库用例不会漏执行；同时排除已列进重跑清单的脚本（027 只重跑两遍，不再整份执行
     * 第三次）。如果目录顺序与计划对不上就报错，不静默跳过。</p>
     */
    public static List<String> oneShotScripts() {
        List<String> ordered = MigrationScripts.pathsInOrder().stream()
                .map(path -> path.getFileName().toString())
                .toList();
        int chainEnd = ordered.indexOf(CHAIN_LAST_SCRIPT);
        int last = ordered.indexOf(RUN_ARTIFACT_SCRIPT);
        if (chainEnd < 0 || last < 0 || last < chainEnd) {
            throw new IllegalStateException("迁移目录顺序与阶段三计划不一致");
        }
        return ordered.subList(chainEnd + 1, last + 1).stream()
                .filter(name -> !RERUN_TWICE_SCRIPTS.contains(name))
                .toList();
    }

    /**
     * 7 张测试控制表的真库用例用：一次性脚本去掉 032，表还在。
     *
     * <p>032 会把这 7 张表删掉，验收用例就没有东西可测；所以它跑在 032 之前的结构上，
     * 其余一次性脚本（含 031、033）照常应用，业务表与正式库一致。</p>
     */
    public static List<String> oneShotScriptsKeepingTestTables() {
        return oneShotScripts().stream()
                .filter(name -> !TEST_CONTROL_TABLES_CLEANUP_SCRIPT.equals(name))
                .toList();
    }

    /**
     * 032 的下行重建空表脚本文本。它不在 migrate.py 的自动迁移序列里，只由操作者用 psql 显式执行；
     * 验收用例读它是为了在临时 schema 上演练「删除、重建、二次删除」。
     */
    public static String step7TestTablesDowngradeScript() {
        return MigrationScripts.rollbackNamed(TEST_CONTROL_TABLES_CLEANUP_DOWNGRADE_SCRIPT);
    }

    /** 真实升级链：init 建表脚本按文件名升序，之后按 migrate.py 的排序规则升到 025。 */
    public static List<Path> upgradeChain() {
        return MigrationStatements.upgradeChainUpTo(CHAIN_LAST_SCRIPT);
    }

    /** 升级链里属于 upgrades 的脚本名（去掉 init 建表脚本），供单测核对已应用范围没有缺口。 */
    public static List<String> upgradeChainScriptNames() {
        Set<Path> upgradePaths = new HashSet<>(MigrationScripts.pathsInOrder());
        return upgradeChain().stream()
                .filter(upgradePaths::contains)
                .map(path -> path.getFileName().toString())
                .toList();
    }
}
