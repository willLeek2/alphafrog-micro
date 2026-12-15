package world.willfrog.externalinfo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 原文地址（oss_url）前缀到文档类型的映射配置。
 *
 * <p>前缀规则按配置顺序匹配，取第一个命中的规则；配置为空时使用内置的常见前缀兜底。</p>
 */
@ConfigurationProperties(prefix = "alphafrog.rag.document-source")
public class DocumentSourceProperties {

    public static final String DOC_TYPE_ANNOUNCEMENT = "announcement";
    public static final String DOC_TYPE_RESEARCH_REPORT = "research_report";

    private List<PrefixRule> prefixes = new ArrayList<>();

    public List<PrefixRule> getPrefixes() {
        return prefixes;
    }

    public void setPrefixes(List<PrefixRule> prefixes) {
        this.prefixes = prefixes == null ? new ArrayList<>() : new ArrayList<>(prefixes);
    }

    /**
     * 返回当前生效的前缀规则：配置了有效规则时按配置顺序返回，否则返回内置默认规则。
     */
    public List<PrefixRule> effectivePrefixes() {
        List<PrefixRule> valid = new ArrayList<>();
        if (prefixes != null) {
            for (PrefixRule rule : prefixes) {
                if (rule != null && hasText(rule.getPrefix()) && hasText(rule.getDocType())) {
                    valid.add(rule);
                }
            }
        }
        if (!valid.isEmpty()) {
            return List.copyOf(valid);
        }
        return defaultPrefixes();
    }

    /** 内置兜底前缀规则：公告与研报。 */
    public static List<PrefixRule> defaultPrefixes() {
        return List.of(
                new PrefixRule("/ann/", DOC_TYPE_ANNOUNCEMENT),
                new PrefixRule("/research/", DOC_TYPE_RESEARCH_REPORT)
        );
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** 单条前缀规则：路径包含 prefix 即认为属于 docType。 */
    public static class PrefixRule {

        private String prefix;
        private String docType;

        public PrefixRule() {
        }

        public PrefixRule(String prefix, String docType) {
            this.prefix = prefix;
            this.docType = docType;
        }

        public String getPrefix() {
            return prefix;
        }

        public void setPrefix(String prefix) {
            this.prefix = prefix;
        }

        public String getDocType() {
            return docType;
        }

        public void setDocType(String docType) {
            this.docType = docType;
        }
    }
}
