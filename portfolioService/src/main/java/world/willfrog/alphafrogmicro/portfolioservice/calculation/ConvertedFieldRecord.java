package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

/**
 * 转换层输出：宽表一行拆出的「字段加取值」记录。
 */
@Data
@Builder
public class ConvertedFieldRecord {
    private String objectId;
    private String fieldId;
    private Object businessDate;
    private String availableAt;
    private String value;
    private Boolean isNull;
    private String source;
}
