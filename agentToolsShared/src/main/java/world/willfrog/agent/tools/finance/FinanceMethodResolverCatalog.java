package world.willfrog.agent.tools.finance;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 由内存中的 yaml 规格构造紧凑目录片段，并暴露目录字节摘要。
 *
 * <p>不再读取编译插件生成的 resolver-catalog.json。</p>
 */
@Component
@Slf4j
public class FinanceMethodResolverCatalog {

    private final String catalogDigest;
    private final String compactCatalogText;
    private final List<ResolverCatalogEntry> entries;

    public FinanceMethodResolverCatalog(FinanceMethodSpecCatalog specCatalog) {
        this.entries = specCatalog.listAll().stream()
                .map(this::toEntry)
                .sorted(Comparator.comparing(ResolverCatalogEntry::methodId))
                .collect(Collectors.toList());
        this.compactCatalogText = renderCompactText(entries);
        this.catalogDigest = sha256(compactCatalogText.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 返回当前 resolver 目录的 sha256 摘要。
     */
    public String getCatalogDigest() {
        return catalogDigest;
    }

    /**
     * 返回按稳定顺序渲染的紧凑目录文本。
     */
    public String getCompactCatalogText() {
        return compactCatalogText;
    }

    /**
     * 返回按 methodId 排序后的目录条目（只读视图）。
     */
    public List<ResolverCatalogEntry> getEntries() {
        return Collections.unmodifiableList(entries);
    }

    private ResolverCatalogEntry toEntry(FinanceMethodSpec spec) {
        FinanceMethodSpec.FinanceResolverHints hints = spec.getResolverHints();
        List<String> aliases = hints == null ? List.of() : hints.getAliases();
        List<String> phrases = hints == null ? List.of() : hints.getCommonPhrases();
        List<ClarificationDimension> dimensions = hints == null
                ? List.of()
                : hints.getClarificationDimensions().stream()
                .map(d -> new ClarificationDimension(d.getId(), d.getQuestion()))
                .collect(Collectors.toList());
        return new ResolverCatalogEntry(
                spec.getMethodId(),
                spec.getVersion(),
                spec.getSpecDigest(),
                spec.getDisplayName(),
                aliases,
                phrases,
                dimensions
        );
    }

    private String renderCompactText(List<ResolverCatalogEntry> entries) {
        StringBuilder sb = new StringBuilder();
        sb.append("当前可用金融方法目录（按 methodId 排序）：\n");
        for (ResolverCatalogEntry e : entries) {
            sb.append("- ").append(e.methodId()).append(" ").append(e.version());
            sb.append(" / ").append(e.displayName()).append("  ").append(e.specDigest()).append("\n");
            if (!e.aliases().isEmpty()) {
                sb.append("  别名：").append(String.join("、", e.aliases())).append("\n");
            }
            if (!e.commonPhrases().isEmpty()) {
                sb.append("  常见说法：").append(String.join("；", e.commonPhrases())).append("\n");
            }
            if (!e.clarificationDimensions().isEmpty()) {
                sb.append("  待澄清维度：").append(e.clarificationDimensions().stream()
                        .map(ClarificationDimension::question)
                        .collect(Collectors.joining("；"))).append("\n");
            }
        }
        return sb.toString();
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            return "sha256:" + java.util.HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * 解析器目录条目，只包含用于候选判断的最小字段。
     */
    public record ResolverCatalogEntry(
            String methodId,
            String version,
            String specDigest,
            String displayName,
            List<String> aliases,
            List<String> commonPhrases,
            List<ClarificationDimension> clarificationDimensions
    ) {
    }

    public record ClarificationDimension(String id, String question) {
    }
}
