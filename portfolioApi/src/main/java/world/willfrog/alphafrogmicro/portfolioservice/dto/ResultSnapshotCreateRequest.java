package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class ResultSnapshotCreateRequest {
    /** 估值日期，格式 yyyy-MM-dd；省略时按估值服务默认日期。 */
    @Size(max = 10)
    private String date;

    /** 保存时必须为手动分仓 MANUAL。 */
    @Size(max = 16)
    private String silo;

    /** 页面哈希，对应估值响应里组合版本固定为 0 的 SHA-256。 */
    @Size(max = 64)
    private String expectedContentSha256;
}
