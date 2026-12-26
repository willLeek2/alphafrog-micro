package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotStatusLogPo;

@Mapper
public interface ResultSnapshotStatusLogMapper {

    int insert(ResultSnapshotStatusLogPo po);
}
