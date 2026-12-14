package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class AssetSearchHit {
    private String tsCode;
    private String name;
    private String symbolType;
    private String exchange;
    private String currency;
    private String listStatus;
    private boolean available;
}
