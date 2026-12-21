package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Set;

/**
 * 校验说明字段与按决策时点取数的入参。
 */
public final class CalculationRequestValidator {
    private static final Set<String> AVAILABLE_ZONE_IDS = Set.copyOf(ZoneId.getAvailableZoneIds());

    private CalculationRequestValidator() {
    }

    public static void validateDescribe(DescribeFieldsRequest request) {
        if (request == null) {
            throw new InvalidCalculationRequestException("objectType 不能为空");
        }
        CalculationObjectType.parse(request.getObjectType());
        validateOptionalSymbolType(request.getSymbolType(), request.getObjectType(), request.getObjectId());
    }

    public static void validateFetch(FetchSeriesRequest request) {
        if (request == null) {
            throw new InvalidCalculationRequestException("objectType 不能为空");
        }
        String objectType = request.getObjectType();
        String objectId = request.getObjectId();
        CalculationObjectType.parse(objectType);
        if (objectId == null || objectId.isBlank()) {
            throw new InvalidCalculationRequestException("objectId 不能为空，" + objectHint(objectType, objectId));
        }
        if (request.getSymbolType() == null || request.getSymbolType().isBlank()) {
            throw new InvalidCalculationRequestException("symbolType 不能为空，" + objectHint(objectType, objectId));
        }
        if (!SymbolTypes.isKnown(request.getSymbolType())) {
            throw new InvalidCalculationRequestException(
                    "symbolType 非法: " + request.getSymbolType() + "，" + objectHint(objectType, objectId));
        }
        if (request.getFields() == null || request.getFields().isEmpty()) {
            throw new InvalidCalculationRequestException("fields 至少一项，" + objectHint(objectType, objectId));
        }
        for (String fieldId : request.getFields()) {
            if (fieldId == null || fieldId.isBlank()) {
                throw new InvalidCalculationRequestException("fields 含空标识，" + objectHint(objectType, objectId));
            }
            if (!MarketInstrumentFieldCatalog.contains(fieldId)) {
                throw new InvalidCalculationRequestException(
                        "字段 " + fieldId + " 不在字段清单中，" + objectHint(objectType, objectId));
            }
        }
        LocalDate fromDate = parseDate(request.getFromDate(), "fromDate", objectType, objectId);
        LocalDate toDate = parseDate(request.getToDate(), "toDate", objectType, objectId);
        if (toDate.isBefore(fromDate)) {
            throw new InvalidCalculationRequestException(
                    "toDate 不得早于 fromDate，" + objectHint(objectType, objectId));
        }
        parseDecisionTime(request.getDecisionTime(), objectType, objectId);
        resolveTimezone(request.getTimezone(), request.getSymbolType(), objectType, objectId);
    }

    public static OffsetDateTime parseDecisionTime(String decisionTime, String objectType, String objectId) {
        if (decisionTime == null || decisionTime.isBlank()) {
            throw new InvalidCalculationRequestException(
                    "decisionTime 必须带时区偏移，" + objectHint(objectType, objectId));
        }
        try {
            return OffsetDateTime.parse(decisionTime.trim());
        } catch (DateTimeParseException ex) {
            throw new InvalidCalculationRequestException(
                    "decisionTime 必须带时区偏移，" + objectHint(objectType, objectId));
        }
    }

    public static String resolveTimezone(String timezone, String symbolType, String objectType, String objectId) {
        if (timezone == null || timezone.isBlank()) {
            // 缺省取组合时区。计算对象本版尚未接入组合，先用东八区；不按美股标的改成纽约时区。
            return "Asia/Shanghai";
        }
        String trimmed = timezone.trim();
        if (!isIanaTimezone(trimmed)) {
            throw new InvalidCalculationRequestException(
                    "时区无法识别: " + timezone + "，" + objectHint(objectType, objectId));
        }
        return ZoneId.of(trimmed).getId();
    }

    public static boolean isIanaTimezone(String timezone) {
        return timezone != null && AVAILABLE_ZONE_IDS.contains(timezone);
    }

    private static void validateOptionalSymbolType(String symbolType, String objectType, String objectId) {
        if (symbolType == null || symbolType.isBlank()) {
            return;
        }
        if (!SymbolTypes.isKnown(symbolType)) {
            throw new InvalidCalculationRequestException(
                    "symbolType 非法: " + symbolType + "，" + objectHint(objectType, objectId));
        }
    }

    private static LocalDate parseDate(String raw, String fieldName, String objectType, String objectId) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidCalculationRequestException(fieldName + " 不能为空，" + objectHint(objectType, objectId));
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new InvalidCalculationRequestException(fieldName + " 格式错误，" + objectHint(objectType, objectId));
        }
    }

    static String objectHint(String objectType, String objectId) {
        if (objectId == null || objectId.isBlank()) {
            return "当前对象 " + objectType;
        }
        return "当前对象 " + objectType + " / " + objectId;
    }
}
