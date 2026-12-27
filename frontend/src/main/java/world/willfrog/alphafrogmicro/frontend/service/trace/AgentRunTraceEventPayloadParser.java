package world.willfrog.alphafrogmicro.frontend.service.trace;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * 用流式解析器读取归档事件顶层标量，不构建整棵文档树。
 */
public final class AgentRunTraceEventPayloadParser {

    private static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxStringLength(Integer.MAX_VALUE)
                    .build())
            .build();
    private static final Pattern ERROR_CODE = Pattern.compile("^[A-Za-z][A-Za-z0-9_.-]{0,95}$");

    public record Extracted(
            boolean payloadValid,
            String toolName,
            Long durationMs,
            Boolean hasError,
            String errorCode,
            String errorMessage
    ) {
    }

    private AgentRunTraceEventPayloadParser() {
    }

    public static Extracted parse(String payloadJson) {
        if (payloadJson == null) {
            return invalid();
        }
        JsonParser parser = null;
        try {
            parser = JSON_FACTORY.createParser(payloadJson);
            JsonToken first = parser.nextToken();
            if (first != JsonToken.START_OBJECT) {
                return invalid();
            }
            String toolName = null;
            Long durationMs = null;
            String errorPreview = null;
            String errorMessage = null;
            String errorCodeRaw = null;
            Boolean success = null;
            Boolean businessSuccess = null;
            String resultPreview = null;
            String displaySummary = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.FIELD_NAME) {
                    return invalid();
                }
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                if (value == JsonToken.START_OBJECT || value == JsonToken.START_ARRAY) {
                    parser.skipChildren();
                    continue;
                }
                switch (name) {
                    case "tool_name" -> toolName = readBoundedText(value, parser, 128);
                    case "duration_ms" -> durationMs = readNonNegativeLong(value, parser);
                    case "error_preview" -> errorPreview = readNonBlank(value, parser);
                    case "error_message" -> errorMessage = readNonBlank(value, parser);
                    case "error_code" -> errorCodeRaw = readNonBlank(value, parser);
                    case "success" -> success = readBoolean(value);
                    case "business_success" -> businessSuccess = readBoolean(value);
                    case "result_preview" -> resultPreview = readNonBlank(value, parser);
                    case "display_summary" -> displaySummary = readNonBlank(value, parser);
                    default -> {
                        if (value != null && value.isStructStart()) {
                            parser.skipChildren();
                        }
                    }
                }
            }
            if (parser.nextToken() != null) {
                return invalid();
            }
            Boolean hasError = hasError(errorPreview, errorMessage, errorCodeRaw, success, businessSuccess);
            String errorCode = errorCodeRaw != null && ERROR_CODE.matcher(errorCodeRaw).matches()
                    ? errorCodeRaw
                    : null;
            String visibleError = firstNonBlank(errorPreview, errorMessage);
            if (visibleError == null && Boolean.TRUE.equals(hasError)) {
                visibleError = firstNonBlank(resultPreview, displaySummary);
            }
            return new Extracted(true, toolName, durationMs, hasError, errorCode, visibleError);
        } catch (IOException | RuntimeException e) {
            return invalid();
        } finally {
            if (parser != null) {
                try {
                    parser.close();
                } catch (IOException ignored) {
                    // 解析器关闭失败不影响这一行的结果。
                }
            }
        }
    }

    private static Extracted invalid() {
        return new Extracted(false, null, null, null, null, null);
    }

    private static Boolean hasError(String errorPreview, String errorMessage, String errorCode,
                                    Boolean success, Boolean businessSuccess) {
        if (isNonBlank(errorPreview) || isNonBlank(errorMessage) || isNonBlank(errorCode)) {
            return Boolean.TRUE;
        }
        if (success != null) {
            return !success;
        }
        if (businessSuccess != null) {
            return !businessSuccess;
        }
        return null;
    }

    private static String readBoundedText(JsonToken token, JsonParser parser, int maxLen) throws IOException {
        if (token != JsonToken.VALUE_STRING) {
            return null;
        }
        String text = parser.getValueAsString();
        if (text == null || text.isBlank() || text.length() > maxLen) {
            return null;
        }
        return text;
    }

    private static String readNonBlank(JsonToken token, JsonParser parser) throws IOException {
        if (token != JsonToken.VALUE_STRING) {
            return null;
        }
        String text = parser.getValueAsString();
        return isNonBlank(text) ? text : null;
    }

    private static Long readNonNegativeLong(JsonToken token, JsonParser parser) throws IOException {
        if (token != JsonToken.VALUE_NUMBER_INT) {
            return null;
        }
        try {
            long value = parser.getLongValue();
            return value >= 0 ? value : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static Boolean readBoolean(JsonToken token) {
        if (token == JsonToken.VALUE_TRUE) {
            return Boolean.TRUE;
        }
        if (token == JsonToken.VALUE_FALSE) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static String firstNonBlank(String first, String second) {
        if (isNonBlank(first)) {
            return first;
        }
        return isNonBlank(second) ? second : null;
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }
}
