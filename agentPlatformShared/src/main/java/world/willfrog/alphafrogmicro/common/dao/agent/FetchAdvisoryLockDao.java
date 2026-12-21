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
     *
     * <p>返回类型不能声明成 {@code void}：PostgreSQL 的 {@code pg_advisory_xact_lock} 虽然只是加锁、
     * 函数返回值是 void，但这条 SELECT 语句仍然会返回一行结果；MyBatis 执行查询后要按方法的返回类型
     * 构造结果对象，声明成 void 时在真实 PostgreSQL 上会报
     * {@code ExecutorException: No constructor found in void matching [java.lang.Object]}。
     * 因此这里用子查询包一层并固定返回整数 1（可映射成 Integer），调用方只需要「锁已拿到」这个副作用，
     * 可以忽略返回值；仓库里 {@code AgentRunMapper.xml} 的同名用法也是同样的包裹写法。</p>
     *
     * @return 固定为 1；只表示语句已执行并且锁已获取
     */
    @Select("SELECT 1 FROM (SELECT pg_advisory_xact_lock(#{namespace}, #{key})) AS locked")
    Integer acquireXactLock(@Param("namespace") int namespace, @Param("key") int key);
}
