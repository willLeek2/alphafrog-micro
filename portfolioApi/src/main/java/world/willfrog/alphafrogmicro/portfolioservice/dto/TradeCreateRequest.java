package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import lombok.Data;

import java.util.List;

@Data
public class TradeCreateRequest {
    /** 可选分仓，省略按手动分仓；手工买卖只接受手动分仓。 */
    private String silo;
    @Valid
    @NotEmpty
    private List<TradeCreateItem> items;
}
