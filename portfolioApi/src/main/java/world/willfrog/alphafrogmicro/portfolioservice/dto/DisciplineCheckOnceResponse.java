package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.util.List;

@Data
@Builder
public class DisciplineCheckOnceResponse {
    private String checkBatchId;
    private List<DisciplineTriggerEventResponse> events;
    private SiloSnapshot after;
}
