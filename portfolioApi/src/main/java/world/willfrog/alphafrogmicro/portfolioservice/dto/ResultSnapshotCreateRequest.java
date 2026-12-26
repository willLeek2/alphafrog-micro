package world.willfrog.alphafrogmicro.portfolioservice.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class ResultSnapshotCreateRequest {
    /** 估值日期，必填，格式 yyyy-MM-dd。 */
    @NotBlank
    @Size(max = 10)
    private String date;

    /** 保存时必须为手动分仓 MANUAL。 */
    @NotBlank
    @Size(max = 16)
    private String silo;

    /** 页面哈希，对应估值响应里组合版本固定为 0 的 SHA-256。 */
    @NotBlank
    @Size(min = 64, max = 64)
    private String expectedContentSha256;
}
