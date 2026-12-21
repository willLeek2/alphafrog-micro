package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.Valid;
import lombok.Data;

import java.util.List;

@Data
public class HoldingUpsertRequest {
    @Valid
    private List<HoldingUpsertItem> items;
}
