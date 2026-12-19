package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 抓取控制面使用的 PostgreSQL 事务级咨询锁（advisory lock）。
 *
 * <p>{@code pg_advisory_xact_lock(namespace, key)} 只在当前数据库事务期间持有，
 * 事务提交或回滚时由 PostgreSQL 自动释放；两个参数分别是命名空间和键，用两个 int
 * 隔开不同业务（幂等键锁与按管理员配额锁），避免不同的锁意外碰撞。</p>
 *
 * <p>本接口只适用于 PostgreSQL（本仓库生产与测试环境都使用 PostgreSQL）。
 * 调用方必须已经处于 Spring 管理的数据库事务中，否则锁会在单条语句结束后立刻释放。</p>
 */
@Mapper
public interface FetchAdvisoryLockDao {

    /**
     * 在当前事务里获取一把咨询锁；如果其他事务持有同一 (namespace, key) 的锁，会在这里阻塞等待。
     */
    @Select("SELECT pg_advisory_xact_lock(#{namespace}, #{key})")
    void acquireXactLock(@Param("namespace") int namespace, @Param("key") int key);
}
