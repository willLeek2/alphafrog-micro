package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

/**
 * 说明字段请求。{@code symbolType}、{@code objectId} 可选。
 */
@Data
@Builder
public class DescribeFieldsRequest {
    private String objectType;
    private String symbolType;
    private String objectId;
}
