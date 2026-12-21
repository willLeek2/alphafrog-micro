package world.willfrog.alphafrogmicro.common.fetchcontrol;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 抓取控制面两个公共枚举（错误分类、任务事件类型）的契约测试。
 */
class FetchControlEnumsTest {

    @Test
    void fetchErrorCategoryExposesExactlyContractValues() {
        List<String> expected = List.of(
                "MISSING_REQUIRED_PARAM",
                "INVALID_PARAM",
                "UNEXPECTED_EXTERNAL_RESPONSE",
                "TRANSIENT_ERROR",
                "DETERMINISTIC_CONFIG_ERROR",
                "LIMIT_EXCEEDED"
        );
        List<String> actual = Arrays.stream(FetchErrorCategory.values())
                .map(Enum::name)
                .toList();
        assertEquals(expected, actual);
    }

    @Test
    void isTransientIsTrueOnlyForTransientError() {
        for (FetchErrorCategory category : FetchErrorCategory.values()) {
            assertEquals(category == FetchErrorCategory.TRANSIENT_ERROR, category.isTransient(),
                    "isTransient() 只应对 TRANSIENT_ERROR 返回 true，当前分类=" + category);
        }
        assertTrue(FetchErrorCategory.TRANSIENT_ERROR.isTransient());
        assertFalse(FetchErrorCategory.MISSING_REQUIRED_PARAM.isTransient());
        assertFalse(FetchErrorCategory.INVALID_PARAM.isTransient());
        assertFalse(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE.isTransient());
        assertFalse(FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR.isTransient());
        assertFalse(FetchErrorCategory.LIMIT_EXCEEDED.isTransient());
    }

    @Test
    void fromStringOrNullMatchesEveryEnumNameExactly() {
        for (FetchErrorCategory category : FetchErrorCategory.values()) {
            assertSame(category, FetchErrorCategory.fromStringOrNull(category.name()));
        }
    }

    @Test
    void fromStringOrNullIsCaseInsensitiveAndTrimsWhitespace() {
        assertSame(FetchErrorCategory.TRANSIENT_ERROR,
                FetchErrorCategory.fromStringOrNull("transient_error"));
        assertSame(FetchErrorCategory.TRANSIENT_ERROR,
                FetchErrorCategory.fromStringOrNull("  TrAnSiEnT_ErRoR \t"));
        assertSame(FetchErrorCategory.LIMIT_EXCEEDED,
                FetchErrorCategory.fromStringOrNull("\nLIMIT_EXCEEDED "));
        assertSame(FetchErrorCategory.MISSING_REQUIRED_PARAM,
                FetchErrorCategory.fromStringOrNull("missing_required_param"));
        assertSame(FetchErrorCategory.INVALID_PARAM,
                FetchErrorCategory.fromStringOrNull(" invalid_param "));
        assertSame(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE,
                FetchErrorCategory.fromStringOrNull("unexpected_external_response"));
        assertSame(FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR,
                FetchErrorCategory.fromStringOrNull("deterministic_config_error"));
        // 全角空格也算空白，strip() 会去掉
        assertSame(FetchErrorCategory.TRANSIENT_ERROR,
                FetchErrorCategory.fromStringOrNull("　TRANSIENT_ERROR　"));
    }

    @Test
    void fromStringOrNullReturnsNullForNullOrUnknownValues() {
        assertNull(FetchErrorCategory.fromStringOrNull(null));
        assertNull(FetchErrorCategory.fromStringOrNull(""));
        assertNull(FetchErrorCategory.fromStringOrNull("   \t \n"));
        assertNull(FetchErrorCategory.fromStringOrNull("UNKNOWN"));
        assertNull(FetchErrorCategory.fromStringOrNull("TRANSIENT"));
        assertNull(FetchErrorCategory.fromStringOrNull("TRANSIENT_ERROR_EXTRA"));
        assertNull(FetchErrorCategory.fromStringOrNull("UNEXPECTED_RESPONSE"));
        assertNull(FetchErrorCategory.fromStringOrNull("TRANSIENT-ERROR"));
    }

    @Test
    void fetchTaskEventTypeExposesExactlyContractValues() {
        List<String> expected = List.of(
                "DISPATCHED",
                "STARTED",
                "HEARTBEAT_TIMEOUT",
                "CANCELLED",
                "STOPPED_BY_FAILURE_THRESHOLD",
                "LIMIT_EXCEEDED",
                "COMPLETED",
                "FAILED",
                "ATTEMPT_RESULT",
                "STATUS_CHANGED"
        );
        List<String> actual = Arrays.stream(FetchTaskEventType.values())
                .map(Enum::name)
                .toList();
        assertEquals(expected, actual);
        assertEquals(expected.size(), FetchTaskEventType.values().length);
    }
}
