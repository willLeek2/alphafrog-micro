package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.Valid;
import lombok.Data;

import java.util.List;

/**
 * 手动分仓一次补录多笔历史操作。整批校验，有一笔不通过就整批不入账。
 * 每笔字段约束与单笔录入一致（见 TradeCreateItem）。
 */
@Data
public class TradeBatchCreateRequest {
    /** 可选，只能是手动分仓；省略按手动分仓。 */
    private String silo;

    @Valid
    private List<TradeCreateItem> items;
}
