package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

/**
 * 统一格式序列中的一个点。业务日期保留来源原值原类型；可用时间为空表示取数时不按它过滤。
 */
@Data
@Builder
public class SeriesItem {
    private Object businessDate;
    private String availableAt;
    private String value;
    private Boolean isNull;
    private String source;
}
