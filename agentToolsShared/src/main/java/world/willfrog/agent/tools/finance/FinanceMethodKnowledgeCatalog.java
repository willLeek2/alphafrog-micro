package world.willfrog.agent.tools.finance;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * 按 methodId 映射到仓库内已提交的方法知识正文。
 */
@Component
@Slf4j
public class FinanceMethodKnowledgeCatalog {

    public FinanceMethodKnowledgeCatalog(ObjectMapper objectMapper) {
        // ObjectMapper 保留给 Spring 构造签名兼容；知识正文按 classpath 文件存在性解析。
    }

    /**
     * 按方法三元组查找知识文档章节。
     *
     * @return 若对应 markdown 存在则返回文档路径与章节锚点，否则返回空。
     */
    public Optional<KnowledgeEntry> resolve(String methodId, String version, String specDigest) {
        if (methodId == null || methodId.isBlank()) {
            return Optional.empty();
        }
        int idx = methodId.lastIndexOf('.');
        String baseName = idx < 0 ? methodId : methodId.substring(idx + 1);
        String resource = "finance/method-knowledge/v1/" + baseName + ".md";
        if (!classpathExists(resource)) {
            return Optional.empty();
        }
        String section = "#" + methodId.replace('.', '-');
        return Optional.of(new KnowledgeEntry(resource, section));
    }

    private boolean classpathExists(String path) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) {
            cl = getClass().getClassLoader();
        }
        try (InputStream is = cl.getResourceAsStream(path)) {
            return is != null;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 知识条目：文档路径与章节锚点。
     */
    public record KnowledgeEntry(String document, String section) {
    }
}
