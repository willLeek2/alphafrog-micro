package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

import java.util.Map;

/**
 * 转换层输入：行情宽表的一行。业务日期和可用时间原样携带。
 */
@Data
@Builder
public class WideQuoteRow {
    private String objectId;
    private String symbolType;
    private Object businessDate;
    private String availableAt;
    private String source;
    private Map<String, String> values;

    public String rawValue(String fieldId) {
        if (values == null || !values.containsKey(fieldId)) {
            return null;
        }
        return values.get(fieldId);
    }
}
