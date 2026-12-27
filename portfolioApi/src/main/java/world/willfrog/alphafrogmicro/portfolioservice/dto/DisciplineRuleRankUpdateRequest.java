package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.Valid;
import lombok.Data;

import java.util.List;

@Data
public class DisciplineRuleRankUpdateRequest {
    @Valid
    private List<Item> items;

    @Data
    public static class Item {
        private Long id;
        private Integer rank;
    }
}
