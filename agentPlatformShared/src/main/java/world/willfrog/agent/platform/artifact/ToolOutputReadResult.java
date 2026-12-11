package world.willfrog.agent.platform.artifact;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 工具输出读取结果：只返回正文或读窗口，不再承载提示词来源。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ToolOutputReadResult {
    private String content;
    private boolean hasMore;
    private int nextOffset;
    private int totalLength;
    /** 014-opt-10：keyword 模式下本次检索范围内的命中总数；非 keyword 模式为 null。 */
    private Integer hitCount;

    public ToolOutputReadResult(String content, boolean hasMore, int nextOffset, int totalLength) {
        this(content, hasMore, nextOffset, totalLength, null);
    }
}
