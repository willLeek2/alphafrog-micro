package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 按字段分组的序列。元数据与字段说明一致。
 */
@Data
@Builder
public class FieldSeries {
    private String fieldId;
    private ValueType valueType;
    private String unit;
    private AdjustmentBasis adjustmentBasis;
    private Boolean hasAvailableTime;
    private List<SeriesItem> items;
}
