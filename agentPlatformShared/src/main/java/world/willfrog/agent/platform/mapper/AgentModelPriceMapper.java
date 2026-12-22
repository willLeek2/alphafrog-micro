package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.AgentModelPrice;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 模型单价表 {@code alphafrog_agent_model_price} 的插入与查询入口。
 *
 * <p>只提供插入和查询（含 {@code FOR UPDATE} 行锁查询），不提供 UPDATE / DELETE。
 * 历史单价行由数据库触发器禁止修改和删除。</p>
 */
@Mapper
public interface AgentModelPriceMapper {

    int insert(AgentModelPrice row);

    /**
     * 对该模型已有单价行加行锁，供 {@code insertVersion} 在同一事务里校验生效时间并生成版本号。
     * 某个模型还没有任何历史行时，本查询返回空列表，锁不到不存在的行。
     */
    List<AgentModelPrice> lockByModelName(@Param("modelName") String modelName);

    /** 该模型已有行的最大生效时间；没有行时返回 null。 */
    OffsetDateTime selectMaxEffectiveFrom(@Param("modelName") String modelName);

    /**
     * 某日已占用的最大序号。{@code dayPrefix} 为 {@code yyyyMMdd}。
     * 没有该日前缀的版本时返回 0。
     */
    int selectMaxSeqForDay(@Param("modelName") String modelName,
                           @Param("dayPrefix") String dayPrefix);

    /**
     * {@code effective_from <= calledAt} 的最大生效时间；没有匹配行时返回 null。
     */
    OffsetDateTime selectLatestEffectiveFrom(@Param("modelName") String modelName,
                                             @Param("calledAt") OffsetDateTime calledAt);

    /**
     * 读取指定模型在某一个生效时间的全部行，供配置冲突检查使用。
     * 唯一约束已防止同一生效时间出现两行；若仍查出两行，调用方记为未定价。
     */
    List<AgentModelPrice> selectByModelAndEffectiveFrom(@Param("modelName") String modelName,
                                                        @Param("effectiveFrom") OffsetDateTime effectiveFrom);
}
