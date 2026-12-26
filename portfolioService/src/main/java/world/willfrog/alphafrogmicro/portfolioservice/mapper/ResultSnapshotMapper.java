package world.willfrog.alphafrogmicro.portfolioservice.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.alphafrogmicro.portfolioservice.domain.ResultSnapshotPo;

import java.time.OffsetDateTime;
import java.util.List;

@Mapper
public interface ResultSnapshotMapper {

    String applyLockTimeout();

    int insert(ResultSnapshotPo po);

    ResultSnapshotPo findByIdAndPortfolioAndUser(@Param("id") Long id,
                                                 @Param("portfolioId") Long portfolioId,
                                                 @Param("userId") String userId);

    ResultSnapshotPo findByIdempotencyKey(@Param("userId") String userId,
                                          @Param("portfolioId") Long portfolioId,
                                          @Param("idempotencyKey") String idempotencyKey);

    long countByUserId(@Param("userId") String userId);

    Integer maxVersionSeq(@Param("versionChainId") String versionChainId);

    long countByChain(@Param("versionChainId") String versionChainId);

    ResultSnapshotPo findAvailableByChain(@Param("versionChainId") String versionChainId);

    ResultSnapshotPo findLatestByChain(@Param("versionChainId") String versionChainId);

    List<ResultSnapshotPo> listByPortfolio(@Param("portfolioId") Long portfolioId,
                                           @Param("userId") String userId,
                                           @Param("offset") int offset,
                                           @Param("limit") int limit);

    long countByPortfolio(@Param("portfolioId") Long portfolioId, @Param("userId") String userId);

    int demoteAvailable(@Param("id") Long id,
                        @Param("toStatus") String toStatus,
                        @Param("statusChangedAt") OffsetDateTime statusChangedAt);

    int setSupersededBySnapshotId(@Param("id") Long id,
                                  @Param("supersededBySnapshotId") Long supersededBySnapshotId);
}
