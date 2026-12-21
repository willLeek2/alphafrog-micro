package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * 字段清单一项：标识、中文名、类型、单位、复权方式、是否有可用时间。
 */
@Getter
@Builder(toBuilder = true)
@EqualsAndHashCode
public class FieldDescriptor {
    private final String fieldId;
    private final String displayName;
    private final ValueType valueType;
    private final String unit;
    private final AdjustmentBasis adjustmentBasis;
    private final Boolean hasAvailableTime;
}
