package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 说明字段响应。预留类别不得用空 {@code fields} 冒充可用。
 */
@Data
@Builder
public class DescribeFieldsResponse {
    private String objectType;
    private String providerVersion;
    private List<FieldDescriptor> fields;
}
