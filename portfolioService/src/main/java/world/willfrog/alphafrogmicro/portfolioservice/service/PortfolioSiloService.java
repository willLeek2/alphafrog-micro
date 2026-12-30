package world.willfrog.alphafrogmicro.portfolioservice.service;

import org.apache.commons.lang3.StringUtils;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;

import java.util.List;

/**
 * 分仓。每个组合固定两个分仓：MANUAL 手动分仓、DISCIPLINE 规则分仓。
 * 建组合时在同一事务里一起建；手工买卖只能进手动分仓。
 * 这里也给组合 02 提供进程内的读取入口。
 */
public interface PortfolioSiloService {

    /** 新建组合时在同一事务里建两个分仓，按手动、纪律的顺序返回；任何一条失败由调用方的事务整体回滚。 */
    List<PortfolioSiloPo> createSilos(Long portfolioId, String userId);

    /** 请求里的分仓取值：空返回 null（未指定），合法返回原值，非法抛 400「分仓只支持手动分仓或纪律分仓」。 */
    static String normalizeOptionalSilo(String silo) {
        String value = StringUtils.trimToNull(silo);
        if (value != null && !PortfolioConstants.SILO_ORDER.contains(value)) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_SILO_VALUE);
        }
        return value;
    }

    /** 组合下指定分仓的记录；组合不存在、不属于当前用户或已归档时 404。 */
    PortfolioSiloPo requireSiloForUser(Long portfolioId, String userId, String silo);

    /**
     * 手工录入用的分仓：不传按手动分仓；传纪律分仓拒绝（纪律分仓只由规则写入）；传其他值 400。
     */
    PortfolioSiloPo requireManualSiloForInput(Long portfolioId, String userId, String silo);

    /** 可选分仓过滤：空返回 null，传了就校验并换成分仓主键。 */
    Long optionalSiloId(Long portfolioId, String userId, String silo);

    List<PortfolioSiloPo> listSilos(Long portfolioId, String userId);

    /** 两个分仓各自的快照（可选日期）。 */
    List<SiloSnapshot> snapshots(Long portfolioId, String userId, String dateText);

    /** 单个分仓的快照（可选日期）。 */
    SiloSnapshot snapshot(Long portfolioId, String userId, String silo, String dateText);

    /** 给组合 02 的进程内读取入口：某分仓截至今天的快照。用户编号与其余接口一样是字符串。 */
    SiloSnapshot getSilo(Long portfolioId, String userId, String silo);

    /** 取含主键的分仓记录，不存在抛 404；给组合 02 的进程内入口。 */
    PortfolioSiloPo requireSilo(long portfolioId, String silo);

    /**
     * 把 JSON 对象按键合并进纪律分仓的扩展字段。只接受 DISCIPLINE；payloadJson 必须是 JSON 对象。
     * 组合不属于当前用户时抛出与 {@link #requireSiloForUser} 相同的业务异常。
     */
    void updatePayload(Long portfolioId, String userId, String silo, String payloadJson);
}
