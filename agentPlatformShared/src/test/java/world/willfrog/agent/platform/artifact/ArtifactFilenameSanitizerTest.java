package world.willfrog.agent.platform.artifact;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ArtifactFilenameSanitizerTest {

    @Test
    void keepsReadableBusinessNames() {
        assertThat(ArtifactFilenameSanitizer.needsSanitize("贵州茅台_近一年收盘价与均线_2025.png"))
                .isFalse();
        assertThat(ArtifactFilenameSanitizer.needsSanitize("hs300_return_drawdown_2024.png"))
                .isFalse();
        assertThat(ArtifactFilenameSanitizer.needsSanitize("chart.png")).isFalse();
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(List.of("chart.png")))
                .containsExactly("chart.png");
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(List.of(
                "20240101.csv",
                "nav20240101.csv",
                "revenue2024.png",
                "hs300pe2024.csv",
                "summaryfinal2024.pdf")))
                .containsExactly(
                        "20240101.csv",
                        "nav20240101.csv",
                        "revenue2024.png",
                        "hs300pe2024.csv",
                        "summaryfinal2024.pdf");
        assertThat(ArtifactFilenameSanitizer.needsSanitize("hs300.png")).isFalse();
        assertThat(ArtifactFilenameSanitizer.needsSanitize("pe.csv")).isFalse();
        assertThat(ArtifactFilenameSanitizer.needsSanitize("2025q1.csv")).isFalse();
        assertThat(ArtifactFilenameSanitizer.needsSanitize("hs300_20240101.csv")).isFalse();
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(List.of(
                "ADBE2024.csv",
                "BABA2024.csv",
                "BAC20240101.csv")))
                .containsExactly("ADBE2024.csv", "BABA2024.csv", "BAC20240101.csv");
    }

    @Test
    void rewritesUuidHashPlaceholderAndCompositeMeta() {
        List<String> originals = List.of(
                "550e8400-e29b-41d4-a716-446655440000.png",
                "deadbeefcafebabe.png",
                "run_output_abcdef12.csv",
                "adv-3f8a9c12e01b.meta.json",
                "adv-3f8a9c12e01b.json",
                "python_script_0123456789abcdef0123456789abcdef.txt",
                "output.png",
                "figure1.jpg",
                "tmp.png",
                "result.csv");
        List<String> displays = ArtifactFilenameSanitizer.assignDisplayNames(originals);
        assertThat(displays).containsExactly(
                "分析图表_1.png",
                "分析图表_2.png",
                "数据表格_1.csv",
                "检索元数据_1.meta.json",
                "检索数据_1.json",
                "补充文件_1.txt",
                "分析图表_3.png",
                "分析图表_4.jpg",
                "分析图表_5.png",
                "数据表格_2.csv");
    }

    @Test
    void stripsCompositeSuffixBeforeMatchingAdvHex() {
        assertThat(ArtifactFilenameSanitizer.stemOf("adv-3f8a9c12e01b.meta.json"))
                .isEqualTo("adv-3f8a9c12e01b");
        assertThat(ArtifactFilenameSanitizer.extensionOf("adv-3f8a9c12e01b.meta.json"))
                .isEqualTo(".meta.json");
        assertThat(ArtifactFilenameSanitizer.needsSanitize("adv-3f8a9c12e01b.meta.json")).isTrue();
    }

    @Test
    void uniquifiesSameReadableNameInOneRun() {
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(List.of("chart.png", "chart.png")))
                .containsExactly("chart.png", "chart_2.png");
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(
                List.of("output.png", "分析图表_1.png", "deadbeefcafebabe.png")))
                .containsExactly("分析图表_1.png", "分析图表_2.png", "分析图表_3.png");
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(
                List.of("data_1735689600000.csv", "data_1735689600000.csv")))
                .containsExactly("data_1735689600000.csv", "data_1735689600000_2.csv");
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(
                List.of("chart_99999999999.png", "chart_99999999999.png")))
                .containsExactly("chart_99999999999.png", "chart_99999999999_2.png");
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(
                List.of("hs300_20240101.csv", "hs300_20240101.csv")))
                .containsExactly("hs300_20240101.csv", "hs300_20240101_2.csv");
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(
                List.of("分析报告_2024.pdf", "分析报告_2024.pdf")))
                .containsExactly("分析报告_2024.pdf", "分析报告_2024_2.pdf");
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(
                List.of("数据表格_2025.csv", "数据表格_2025.csv")))
                .containsExactly("数据表格_2025.csv", "数据表格_2025_2.csv");
    }

    @Test
    void rewritesEightToFifteenCharHexNames() {
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(List.of(
                "deadbeef.png",
                "a1b2c3d4.png",
                "cafebabe.png",
                "abcdefabcdef.png")))
                .containsExactly(
                        "分析图表_1.png",
                        "分析图表_2.png",
                        "分析图表_3.png",
                        "分析图表_4.png");
    }

    @Test
    void yearInTheMiddleOfAHashLikeNameStillRewrites() {
        assertThat(ArtifactFilenameSanitizer.assignDisplayNames(List.of("ab2019cd34ef.png")))
                .containsExactly("分析图表_1.png");
    }

    @Test
    void pythonScriptUuidRefBecomesNumberedName() {
        assertThat(ArtifactFilenameSanitizer.displayNameForPythonScript(
                "parallel-550e8400-e29b-41d4-a716-446655440000-12.py", 1))
                .isEqualTo("计算脚本_1.py");
        assertThat(ArtifactFilenameSanitizer.displayNameForPythonScript("todo-todo_1-2.py", 2))
                .isEqualTo("todo-todo_1-2.py");
    }
}
