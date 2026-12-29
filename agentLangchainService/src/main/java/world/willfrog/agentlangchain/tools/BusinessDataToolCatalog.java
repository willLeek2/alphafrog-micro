package world.willfrog.agentlangchain.tools;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.util.List;

/**
 * 统一业务数据入口的手工工具规格。
 *
 * <p>三个参数属性不带 description/title/comment，参数含义全部写在技能文档里，
 * 因此提示词集合不需要 tool.parameters.queryBusinessData 片段。</p>
 */
public final class BusinessDataToolCatalog {

    private BusinessDataToolCatalog() {
    }

    public static ToolSpecification specification() {
        return ToolSpecification.builder()
                .name("queryBusinessData")
                // 正式说明由 ToolCatalogBuilder 在能力过滤后统一覆盖为权威正文，
                // 这里保留占位，避免旧形态目录在没有该片段时提前读取权威。
                .description("业务数据入口")
                .parameters(JsonObjectSchema.builder()
                        .addProperty("capability", JsonStringSchema.builder().build())
                        .addProperty("params", JsonObjectSchema.builder()
                                .additionalProperties(true)
                                .build())
                        .addProperty("outputFileName", JsonStringSchema.builder().build())
                        .required(List.of("capability", "params", "outputFileName"))
                        .additionalProperties(false)
                        .build())
                .build();
    }
}
