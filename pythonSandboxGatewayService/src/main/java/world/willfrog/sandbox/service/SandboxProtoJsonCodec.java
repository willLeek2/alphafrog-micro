package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Base64;
import java.util.Locale;
import java.util.Set;

/**
 * proto 消息与 Python 沙箱 snake_case JSON 之间的共享编解码器。
 *
 * 网关与沙箱之间的 HTTP 请求/应答体是 snake_case 键的 JSON（沙箱侧模型是
 * 严格类型：键值必须是真实类型、未知键容忍、null 值拒绝），而网关内部业务
 * 对象是 pythonSandbox.proto 的生成消息。本类用 protobuf 运行时描述符
 * （com.google.protobuf.Descriptors）统一承担两个方向的转换，使 proto 成为
 * 字段清单的唯一真实来源：proto 加字段后网关无需再手写任何镜像类或搬运代码。
 *
 * 键名规则：proto 字段名（camelCase，或本就是 snake_case 的名字如
 * downstream_http_status）经 {@link #toSnakeCase} 转为 snake_case，例如
 * memoryLimitBytes → memory_limit_bytes。
 *
 * 序列化规则（{@link #toJson}）：
 *   - 数字一律写成 JSON 数字（int64 也绝不打引号，沙箱侧模型是严格类型）；
 *   - proto3 标量（无显式存在性）只在值不等于缺省值时写键，可选键缺省即整键
 *     缺席，绝不输出 null——发 "key": null 会被沙箱按类型不符拒绝；
 *   - 具备显式存在性的字段（proto3 optional、oneof、嵌套消息）只在已设置时
 *     写键；嵌套消息哪怕为空也写成 {}，保住父消息的 has*() 语义；
 *   - repeated 字段在非空时写成 JSON 数组；在 alwaysEmitFieldNames 登记的字段
 *     即使为空也输出空数组或空串（创建请求里五个基础键保持与既有 HTTP 协议
 *     形态一致，其中 code 必填，两个 CSV 键需区分空串与未携带）。
 *
 * 反序列化规则（{@link #mergeFromJson}）：
 *   - 只遍历 proto 描述符上的字段并按 snake_case 键取值，JSON 里的未知键安全
 *     忽略；键缺失或为 JSON null 时不写入，严格保持 proto3 的存在性语义
 *     （hasRetryable()、hasFinanceRecordChannel()、hasWorkspace() 等不被缺省值
 *     伪造）；skipFieldNames 登记的字段完全不读，防止下游 JSON 伪造网关合成
 *     的字段（如 error_detail，或 getTaskResult 里由外层任务体填写的
 *     task_id/status/error）；
 *   - 枚举按名字查找，找不到合法值时不写入（保持缺省值），让调用方既有的
 *     严格业务协议校验以失败关闭方式拦截未知枚举值；
 *   - repeated 消息元素逐条解码：单条元素仅因 bytes 字段 Base64 非法时跳过
 *     该条并记 warn，绝不令整条结果丢失；其余字段损坏（例如数值无法解析或超出
 *     目标整型范围、元素不是 JSON 对象）一律按损坏响应抛出异常并向上传递；
 *   - 标量转换接受合理的 JSON 数字/布尔/文本表示（含数字文本与布尔文本），
 *     但字段已存在且非 null 时若无法解析、超出目标整型范围或节点形态不符，
 *     立即抛出 IllegalArgumentException 拒绝损坏应答，绝不静默退回缺省值。
 */
public final class SandboxProtoJsonCodec {

    private static final Logger log = LoggerFactory.getLogger(SandboxProtoJsonCodec.class);

    private SandboxProtoJsonCodec() {
    }

    /**
     * proto 字段名（lowerCamel 或本就是 snake_case）转 snake_case。
     * 在小写/数字与大写字母的边界插入下划线后整体转小写；已含下划线的名字
     * （by_task_id、downstream_http_status）不受影响。
     */
    public static String toSnakeCase(String protoFieldName) {
        return protoFieldName.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    /**
     * 序列化 proto 消息为 snake_case JSON 对象节点，所有缺省值字段整键省略。
     */
    public static ObjectNode toJson(MessageOrBuilder message, ObjectMapper mapper) {
        return toJson(message, mapper, Set.of());
    }

    /**
     * 序列化 proto 消息为 snake_case JSON 对象节点。
     *
     * @param alwaysEmitFieldNames 即使等于缺省值/空列表也必须写键的 proto 字段名
     *                             集合（按 proto 原名，如 "datasetIds"）
     */
    public static ObjectNode toJson(MessageOrBuilder message, ObjectMapper mapper,
                                    Set<String> alwaysEmitFieldNames) {
        ObjectNode root = mapper.createObjectNode();
        com.google.protobuf.Descriptors.Descriptor descriptor = message.getDescriptorForType();
        for (com.google.protobuf.Descriptors.FieldDescriptor fd : descriptor.getFields()) {
            String key = toSnakeCase(fd.getName());
            boolean alwaysEmit = alwaysEmitFieldNames.contains(fd.getName());
            if (fd.isRepeated()) {
                int count = message.getRepeatedFieldCount(fd);
                if (count == 0 && !alwaysEmit) {
                    continue;
                }
                ArrayNode array = root.putArray(key);
                for (int i = 0; i < count; i++) {
                    array.add(toValueNode(message.getRepeatedField(fd, i), mapper));
                }
                continue;
            }
            if (fd.hasPresence()) {
                // proto3 optional、oneof、嵌套消息：只在已设置时写键。
                if (!message.hasField(fd)) {
                    continue;
                }
            } else {
                // 普通 proto3 标量：缺省值即"未设置"，整键省略，绝不输出 null。
                Object value = message.getField(fd);
                if (!alwaysEmit && isDefaultValue(fd, value)) {
                    continue;
                }
            }
            root.set(key, toValueNode(message.getField(fd), mapper));
        }
        return root;
    }

    /**
     * 从 snake_case JSON 对象节点反序列化进 proto builder，全部字段可写。
     */
    public static <B extends Message.Builder> B mergeFromJson(JsonNode node, B builder) {
        return mergeFromJson(node, builder, Set.of());
    }

    /**
     * 从 snake_case JSON 对象节点反序列化进 proto builder。
     *
     * @param skipFieldNames 完全不读的 proto 字段名集合（按 proto 原名，如
     *                       "errorDetail"），用于防止下游 JSON 伪造网关合成字段
     */
    public static <B extends Message.Builder> B mergeFromJson(JsonNode node, B builder,
                                                              Set<String> skipFieldNames) {
        if (node == null || !node.isObject()) {
            return builder;
        }
        com.google.protobuf.Descriptors.Descriptor descriptor = builder.getDescriptorForType();
        for (com.google.protobuf.Descriptors.FieldDescriptor fd : descriptor.getFields()) {
            if (skipFieldNames.contains(fd.getName())) {
                continue;
            }
            JsonNode valueNode = node.get(toSnakeCase(fd.getName()));
            if (valueNode == null || valueNode.isNull()) {
                // 键缺失或显式 null 都不写入：严格保持 proto3 存在性语义，
                // 调用方的 has*() 判断不被缺省值伪造。
                continue;
            }
            if (fd.isRepeated()) {
                if (!valueNode.isArray()) {
                    throw new IllegalArgumentException(
                            "Expected JSON array for repeated field " + fd.getName() + ", got: " + valueNode);
                }
                decodeRepeatedField(builder, fd, valueNode);
                continue;
            }
            if (fd.getJavaType() == com.google.protobuf.Descriptors.FieldDescriptor.JavaType.MESSAGE) {
                // 嵌套消息：JSON 里是非 null 对象（哪怕是 {}）就写入子消息，
                // 保住父消息的 has*() == true；非对象视为损坏应答并拒绝。
                if (!valueNode.isObject()) {
                    throw new IllegalArgumentException(
                            "Expected JSON object for message field " + fd.getName() + ", got: " + valueNode);
                }
                Message.Builder child = builder.newBuilderForField(fd);
                mergeFromJson(valueNode, child);
                builder.setField(fd, child.build());
                continue;
            }
            Object decoded = decodeScalar(fd, valueNode);
            if (decoded != null) {
                builder.setField(fd, decoded);
            }
        }
        return builder;
    }

    /**
     * 读取 JSON 对象上的原始字符串字段：键缺失、为 JSON null 或是非值节点时
     * 返回 null，其余按 Jackson 的宽松标量改写转成文本（数字/布尔转字面量）。
     * 供网关做业务协议校验时读取沙箱回传的原始文本。
     */
    public static String textField(JsonNode node, String fieldName) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(fieldName);
        if (value == null || value.isNull() || !value.isValueNode()) {
            return null;
        }
        return value.asText();
    }

    /**
     * 读取 JSON 对象上的布尔字段：键缺失或不是布尔时返回 null（与此前 Jackson
     * 包装类型绑定一致：缺键 = null = 未携带）。
     */
    public static Boolean booleanField(JsonNode node, String fieldName) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(fieldName);
        if (value == null || !value.isBoolean()) {
            return null;
        }
        return value.asBoolean();
    }

    // ------------------------------------------------------------------
    // 序列化辅助
    // ------------------------------------------------------------------

    /** 单个 proto 字段值转 JSON 节点：数字保持数字、bytes 走标准 Base64、枚举取名字、消息递归。 */
    private static JsonNode toValueNode(Object value, ObjectMapper mapper) {
        if (value instanceof ByteString bytes) {
            return TextNode.valueOf(Base64.getEncoder().encodeToString(bytes.toByteArray()));
        }
        if (value instanceof com.google.protobuf.Descriptors.EnumValueDescriptor enumValue) {
            return TextNode.valueOf(enumValue.getName());
        }
        if (value instanceof MessageOrBuilder nested) {
            return toJson(nested, mapper);
        }
        return mapper.valueToTree(value);
    }

    /** 普通 proto3 标量是否等于缺省值（枚举按首值/缺省序号判断）。 */
    private static boolean isDefaultValue(com.google.protobuf.Descriptors.FieldDescriptor fd, Object value) {
        if (fd.getJavaType() == com.google.protobuf.Descriptors.FieldDescriptor.JavaType.ENUM) {
            return ((com.google.protobuf.Descriptors.EnumValueDescriptor) value).getIndex() == 0;
        }
        Object defaultValue = fd.getDefaultValue();
        return value == defaultValue || value.equals(defaultValue);
    }

    // ------------------------------------------------------------------
    // 反序列化辅助
    // ------------------------------------------------------------------

    /**
     * 专门标识 bytes 字段 Base64 解码失败的内部异常：只用于让 repeated 消息元素
     * （如收割产物）在单条 Base64 损坏时跳过该条，同时让其他字段的类型或数值
     * 损坏（普通 IllegalArgumentException）原样向上传递拒绝整个响应。
     */
    private static final class InvalidBase64Exception extends IllegalArgumentException {
        InvalidBase64Exception(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * repeated 字段逐项解码：
     * - 列表内的 null 元素跳过（与既有列表映射一致）；
     * - 消息元素若不是 JSON 对象，按损坏响应抛出异常；
     * - 消息元素仅因 bytes 字段 Base64 非法时跳过该条并记 warn，不令整条结果丢失；
     *   数值非法、越界或其余类型损坏均向上抛出 IllegalArgumentException 拒绝整个响应。
     */
    private static void decodeRepeatedField(Message.Builder builder,
                                            com.google.protobuf.Descriptors.FieldDescriptor fd,
                                            JsonNode arrayNode) {
        if (fd.getJavaType() == com.google.protobuf.Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            for (JsonNode element : arrayNode) {
                if (element == null || element.isNull()) {
                    continue;
                }
                if (!element.isObject()) {
                    throw new IllegalArgumentException(
                            "Expected JSON object element for repeated message field "
                                    + fd.getName() + ", got: " + element);
                }
                Message.Builder child = builder.newBuilderForField(fd);
                try {
                    mergeFromJson(element, child);
                    builder.addRepeatedField(fd, child.build());
                } catch (InvalidBase64Exception malformedBase64) {
                    // 仅单条产物 Base64 非法时跳过该条，其余产物照常解码；
                    // 数值或类型损坏一律向上抛出，不得静默吞掉。
                    log.warn("sandbox.protojson.repeatedElementSkipped: field={}, reason={}",
                            fd.getName(), malformedBase64.getMessage());
                }
            }
            return;
        }
        for (JsonNode element : arrayNode) {
            if (element == null || element.isNull()) {
                continue;
            }
            Object decoded = decodeScalar(fd, element);
            if (decoded != null) {
                builder.addRepeatedField(fd, decoded);
            }
        }
    }

    /**
     * 单值标量解码：按 proto 字段类型把 JSON 数字/布尔/文本节点转成 Java 值。
     * 未知枚举与空字节串返回 null（不写入，保持缺省值以交给既有业务校验或表示零字节）；
     * 其余字段若形态不符、无法解析或超出数值范围，立即抛出 IllegalArgumentException，
     * 绝不把损坏的响应值静默变成 proto3 缺省值。
     */
    private static Object decodeScalar(com.google.protobuf.Descriptors.FieldDescriptor fd, JsonNode valueNode) {
        if (!valueNode.isValueNode()) {
            throw new IllegalArgumentException(
                    "Expected JSON scalar value for field " + fd.getName() + ", got: " + valueNode);
        }
        switch (fd.getJavaType()) {
            case STRING:
                return valueNode.asText();
            case BOOLEAN:
                return decodeBoolean(fd, valueNode);
            case ENUM:
                if (!valueNode.isTextual()) {
                    throw new IllegalArgumentException(
                            "Expected JSON string for enum field " + fd.getName() + ", got: " + valueNode);
                }
                String raw = valueNode.asText().trim();
                if (raw.isEmpty()) {
                    return null;
                }
                // 找不到合法枚举值时不写入（保持缺省值），交给调用方的严格业务
                // 协议校验按失败关闭拦截未知枚举值。
                return fd.getEnumType().findValueByName(raw);
            case BYTE_STRING:
                if (!valueNode.isTextual()) {
                    throw new IllegalArgumentException(
                            "Expected Base64 string for bytes field " + fd.getName() + ", got: " + valueNode);
                }
                String base64 = valueNode.asText();
                if (base64.isBlank()) {
                    return null;
                }
                try {
                    return ByteString.copyFrom(Base64.getDecoder().decode(base64));
                } catch (IllegalArgumentException e) {
                    throw new InvalidBase64Exception(
                            "Invalid Base64 for bytes field " + fd.getName() + ": " + e.getMessage(), e);
                }
            case INT:
                if (valueNode.isNumber()) {
                    if (!valueNode.isIntegralNumber() || !valueNode.canConvertToInt()) {
                        throw new IllegalArgumentException(
                                "Out-of-range or non-integral int32 value for field "
                                        + fd.getName() + ": " + valueNode);
                    }
                    return valueNode.intValue();
                }
                if (valueNode.isTextual()) {
                    return parseInt32Text(fd, valueNode.asText());
                }
                throw new IllegalArgumentException(
                        "Invalid int32 value for field " + fd.getName() + ": " + valueNode);
            case LONG:
                if (valueNode.isNumber()) {
                    if (!valueNode.isIntegralNumber() || !valueNode.canConvertToLong()) {
                        throw new IllegalArgumentException(
                                "Out-of-range or non-integral int64 value for field "
                                        + fd.getName() + ": " + valueNode);
                    }
                    return valueNode.longValue();
                }
                if (valueNode.isTextual()) {
                    return parseInt64Text(fd, valueNode.asText());
                }
                throw new IllegalArgumentException(
                        "Invalid int64 value for field " + fd.getName() + ": " + valueNode);
            case FLOAT:
                if (valueNode.isNumber()) {
                    float f = (float) valueNode.doubleValue();
                    if (!Float.isFinite(f)) {
                        throw new IllegalArgumentException(
                                "Non-finite float value for field " + fd.getName() + ": " + valueNode);
                    }
                    return f;
                }
                if (valueNode.isTextual()) {
                    return parseFloatText(fd, valueNode.asText());
                }
                throw new IllegalArgumentException(
                        "Invalid float value for field " + fd.getName() + ": " + valueNode);
            case DOUBLE:
                if (valueNode.isNumber()) {
                    double d = valueNode.doubleValue();
                    if (!Double.isFinite(d)) {
                        throw new IllegalArgumentException(
                                "Non-finite double value for field " + fd.getName() + ": " + valueNode);
                    }
                    return d;
                }
                if (valueNode.isTextual()) {
                    return parseDoubleText(fd, valueNode.asText());
                }
                throw new IllegalArgumentException(
                        "Invalid double value for field " + fd.getName() + ": " + valueNode);
            default:
                throw new IllegalArgumentException("Unsupported field type for " + fd.getName());
        }
    }

    /** 布尔解码：接受 JSON 布尔、大小写不敏感的 "true"/"false" 文本与 0/1 整数，其余抛出异常。 */
    private static Boolean decodeBoolean(com.google.protobuf.Descriptors.FieldDescriptor fd, JsonNode valueNode) {
        if (valueNode.isBoolean()) {
            return valueNode.asBoolean();
        }
        if (valueNode.isTextual()) {
            String raw = valueNode.asText().trim();
            if ("true".equalsIgnoreCase(raw)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(raw)) {
                return Boolean.FALSE;
            }
            throw new IllegalArgumentException(
                    "Invalid boolean text for field " + fd.getName() + ": " + valueNode);
        }
        if (valueNode.isIntegralNumber() && valueNode.canConvertToInt()) {
            int num = valueNode.intValue();
            if (num == 0) {
                return Boolean.FALSE;
            }
            if (num == 1) {
                return Boolean.TRUE;
            }
        }
        throw new IllegalArgumentException(
                "Invalid boolean value for field " + fd.getName() + ": " + valueNode);
    }

    /** 文本节点转 int32，空白、格式非法或溢出立即抛出异常。 */
    private static Integer parseInt32Text(com.google.protobuf.Descriptors.FieldDescriptor fd, String text) {
        String raw = text == null ? "" : text.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Blank int32 text for field " + fd.getName());
        }
        try {
            return Integer.valueOf(Integer.parseInt(raw));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid int32 text for field " + fd.getName() + ": " + text, e);
        }
    }

    /** 文本节点转 int64，空白、格式非法或溢出立即抛出异常。 */
    private static Long parseInt64Text(com.google.protobuf.Descriptors.FieldDescriptor fd, String text) {
        String raw = text == null ? "" : text.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Blank int64 text for field " + fd.getName());
        }
        try {
            return Long.valueOf(Long.parseLong(raw));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid int64 text for field " + fd.getName() + ": " + text, e);
        }
    }

    private static Object parseFloatText(com.google.protobuf.Descriptors.FieldDescriptor fd, String text) {
        String raw = text == null ? "" : text.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Blank float text for field " + fd.getName());
        }
        try {
            float parsed = Float.parseFloat(raw);
            if (!Float.isFinite(parsed)) {
                throw new IllegalArgumentException(
                        "Non-finite float text for field " + fd.getName() + ": " + text);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid float text for field " + fd.getName() + ": " + text, e);
        }
    }

    private static Object parseDoubleText(com.google.protobuf.Descriptors.FieldDescriptor fd, String text) {
        String raw = text == null ? "" : text.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Blank double text for field " + fd.getName());
        }
        try {
            double parsed = Double.parseDouble(raw);
            if (!Double.isFinite(parsed)) {
                throw new IllegalArgumentException(
                        "Non-finite double text for field " + fd.getName() + ": " + text);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid double text for field " + fd.getName() + ": " + text, e);
        }
    }
}
