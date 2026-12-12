package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptBodyType;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按测试加载的批次清单导出第二阶段清单：导出工具片段，另加两条 searchStock 隐藏说明。
 */
final class PromptStage2BatchCatalog {
    static final String BASELINE_COMMIT = "c241f5c0f2f04ab021faac354af274368543c039";
    static final String HIDDEN_DESCRIPTION_KEY = "tool.marketQueryHidden.description.searchStock";
    static final String HIDDEN_CAPABILITY_KEY = "tool.marketQueryHidden.capability.searchStock";
    static final String RESOURCE_PATH = "prompt-import/stage2-batch.json";
    static final List<String> PLATFORM_OBJECTS_KEYS = List.of(
            "tool.description.listMyData",
            "tool.description.executePython",
            "tool.description.promoteDatasetToPlatform");

    private static final String SOURCE_NAME = "alphafrog-micro";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private PromptStage2BatchCatalog() {
    }

    static Map<String, Object> document() {
        return documentFrom(PromptAuthority.forTesting(PromptBatchBodies::loadResource));
    }

    static Map<String, Object> documentFrom(PromptAuthority authority) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (var draft : PromptBootstrapExporter.export(authority).classpathBaseline().fragments()) {
            items.add(createPromptItem(draft.fragment(), draft.purpose(), draft.body(), draft.bodyType(),
                    draft.variables(), draft.utf8Sha256()));
        }
        items.add(hiddenItem(HIDDEN_DESCRIPTION_KEY, "TOOL_DESCRIPTION",
                PromptBatchBodies.body(HIDDEN_DESCRIPTION_KEY)));
        items.add(hiddenItem(HIDDEN_CAPABILITY_KEY, "TOOL_CAPABILITY",
                PromptBatchBodies.body(HIDDEN_CAPABILITY_KEY)));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("baselineCommit", BASELINE_COMMIT);
        root.put("memberCount", items.size());
        root.put("items", items);
        return root;
    }

    static String toJson(Map<String, Object> document) {
        try {
            DefaultPrettyPrinter printer = new DefaultPrettyPrinter();
            printer.indentObjectsWith(new DefaultIndenter("  ", "\n"));
            printer.indentArraysWith(new DefaultIndenter("  ", "\n"));
            return JSON.writer(printer).writeValueAsString(document) + "\n";
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("批次清单无法写成 JSON", invalid);
        }
    }

    static void writeTo(Path batchFile, Path noteFile) throws IOException {
        Map<String, Object> document = document();
        Files.createDirectories(batchFile.getParent());
        Files.writeString(batchFile, toJson(document), StandardCharsets.UTF_8);
        int memberCount = (Integer) document.get("memberCount");
        String note = """
                # 第二阶段批次清单成员数

                基线提交 `%s`。
                批次文件 `agentPlatformShared/src/test/resources/prompt-import/stage2-batch.json`。
                成员数：%d。
                导出工具 `PromptBootstrapExporter` 生成 %d 条。另外两条隐藏说明是 `tool.marketQueryHidden.description.searchStock` 与 `tool.marketQueryHidden.capability.searchStock`。
                本清单不调用把默认集合指针切到新版本的接口，也不对实验平台执行批次写入。
                """.formatted(BASELINE_COMMIT, memberCount, memberCount - 2);
        Files.writeString(noteFile, note, StandardCharsets.UTF_8);
    }

    static String bodyOf(Map<String, Object> document, String fragment) {
        for (Object raw : (List<?>) document.get("items")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) raw;
            if (fragment.equals(item.get("key"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> request = (Map<String, Object>) item.get("request");
                @SuppressWarnings("unchecked")
                Map<String, Object> version = (Map<String, Object>) request.get("initialVersion");
                return String.valueOf(version.get("body"));
            }
        }
        throw new IllegalArgumentException("批次清单没有片段 " + fragment);
    }

    private static Map<String, Object> hiddenItem(String fragment, String purpose, String body) {
        return createPromptItem(fragment, purpose, body, PromptBodyType.FIXED, List.of(), sha256(body));
    }

    private static Map<String, Object> createPromptItem(String fragment, String purpose, String body,
                                                         PromptBodyType bodyType,
                                                         List<PromptBootstrapExporter.VariableDraft> variables,
                                                         String utf8Sha256) {
        Map<String, Object> version = new LinkedHashMap<>();
        version.put("body", body);
        version.put("bodyType", protobufBodyType(bodyType));
        version.put("purpose", purpose);
        List<Map<String, Object>> declared = declaredVariables(bodyType, variables);
        if (!declared.isEmpty()) {
            version.put("variables", declared);
        }
        Map<String, Object> origin = new LinkedHashMap<>();
        origin.put("sourceName", SOURCE_NAME);
        origin.put("sourceRevision", BASELINE_COMMIT);
        origin.put("sourceSha256", utf8Sha256);
        version.put("importOrigin", origin);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("name", fragment);
        request.put("initialVersion", version);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("operation", "CreatePrompt");
        item.put("key", fragment);
        item.put("request", request);
        return item;
    }

    private static String protobufBodyType(PromptBodyType bodyType) {
        if (bodyType == PromptBodyType.TEMPLATE) {
            return "PROMPT_BODY_TEMPLATE";
        }
        return "PROMPT_BODY_FIXED";
    }

    private static List<Map<String, Object>> declaredVariables(PromptBodyType bodyType,
                                                                List<PromptBootstrapExporter.VariableDraft> variables) {
        if (bodyType != PromptBodyType.TEMPLATE || variables == null || variables.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> declared = new ArrayList<>();
        for (var variable : variables) {
            if (variable.required() == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", variable.name());
            item.put("required", variable.required());
            item.put("allowEmpty", Boolean.TRUE.equals(variable.allowEmpty()));
            if (variable.defaultValue() != null) {
                item.put("defaultValue", variable.defaultValue());
            }
            declared.add(item);
        }
        return declared;
    }

    private static String sha256(String body) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(body));
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(encoded);
            return HexFormat.of().formatHex(digest.digest());
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("待导出正文无法无损编码成 UTF-8");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK 缺少 SHA-256", impossible);
        }
    }
}
