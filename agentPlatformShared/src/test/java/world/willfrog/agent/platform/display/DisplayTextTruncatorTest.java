package world.willfrog.agent.platform.display;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DisplayTextTruncatorTest {

    @Test
    void truncateQuery_shortTextUnchanged() {
        assertEquals("新能源汽车", DisplayTextTruncator.truncateQuery("新能源汽车", 28));
    }

    @Test
    void truncateQuery_longChineseTextPrefersPunctuationOrSpaceBoundary() {
        String raw = "帮我研究新能源汽车产业链上中下游重点公司的盈利变化，并给出结论";
        String out = DisplayTextTruncator.truncateQuery(raw, 28);
        assertTrue(out.endsWith("…"));
        assertTrue(out.codePointCount(0, out.length()) <= 29);
        assertFalse(out.contains("帮我研究新能源汽车产业链上中下游重点公司的盈利变化，并给出结论"));
    }

    @Test
    void truncateQuery_neverSplitsSurrogatePairEvenWhenEmojiAtCutBoundary() {
        // 每个表情占 2 个 UTF-16 编码单元，但只算 1 个码点。
        String raw = "😀".repeat(30);
        String out = DisplayTextTruncator.truncateQuery(raw, 28);
        assertTrue(out.endsWith("…"));
        int bodyCodePoints = out.substring(0, out.length() - 1).codePointCount(0, out.length() - 1);
        assertTrue(bodyCodePoints <= 28);
        assertValidUtf16(out);
        assertNoLoneSurrogate(out);
    }

    @Test
    void truncateQuery_mixedEmojiAndTextDoesNotCutPair() {
        String raw = "查询😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀的基金净值";
        String out = DisplayTextTruncator.truncateQuery(raw, 28);
        assertNoLoneSurrogate(out);
        assertTrue(out.endsWith("…"));
    }

    @Test
    void truncateCodePoints_handlesNullAndShort() {
        assertEquals(null, DisplayTextTruncator.truncateCodePoints(null, 5));
        assertEquals("abc", DisplayTextTruncator.truncateCodePoints("abc", 5));
        String out = DisplayTextTruncator.truncateCodePoints("abcdef", 3);
        assertEquals("abc…", out);
    }

    @Test
    void boundUtf16_staysWithinLimitAndPreservesSurrogates() {
        String raw = "😀".repeat(200);
        String out = DisplayTextTruncator.boundUtf16(raw, 256);
        assertTrue(out.length() <= 256);
        assertNoLoneSurrogate(out);
        assertTrue(out.endsWith("…"));
    }

    @Test
    void singleLine_replacesNewlinesAndCollapsesWhitespace() {
        assertEquals("第一行 第二行", DisplayTextTruncator.singleLine(" 第一行\n\t第二行 "));
    }

    @Test
    void cleanSearchQuery_stripsRedundantSearchSyntax() {
        assertEquals("site:foo.com 新能源汽车 产业链",
                DisplayTextTruncator.cleanSearchQuery("site:foo.com \"新能源汽车\"\n 产业链"));
    }

    private static void assertValidUtf16(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                assertTrue(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)));
                i++;
            } else {
                assertFalse(Character.isLowSurrogate(ch));
            }
        }
    }

    private static void assertNoLoneSurrogate(String text) {
        assertValidUtf16(text);
    }
}
