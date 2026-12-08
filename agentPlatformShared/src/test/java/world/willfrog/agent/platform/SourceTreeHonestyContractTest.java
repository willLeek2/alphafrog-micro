package world.willfrog.agent.platform;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SourceTreeHonestyContractTest {

    private final Path moduleRoot = Path.of(System.getProperty("user.dir"));

    @Test
    void acceptanceDirectory_shouldDeclareNonProductionBoundary() {
        assertThat(moduleRoot.resolve("src/acceptance/README.md")).exists();
        // 验收用的测试类只住在 src/acceptance/test-java：默认测试源码里不再有它们，默认构建就不会执行它们。
        assertThat(moduleRoot.resolve("src/test/java/world/willfrog/agent/platform/childrun/ChildRunAcceptanceControlsTest.java"))
                .doesNotExist();
        assertThat(moduleRoot.resolve("src/test/java/world/willfrog/agent/platform/mapper/AcceptanceReleasePointMapperBindingTest.java"))
                .doesNotExist();
    }

    @Test
    void mainSourceTree_shouldNotContainAcceptanceCode() throws Exception {
        // 验收用的放行点映射接口、映射文件与子运行控制解析规则搬到了 src/acceptance：
        // 默认主源码与主资源里既没有这些文件，也没有任何文件提到它们。
        assertThat(moduleRoot.resolve("src/main/java/world/willfrog/agent/platform/mapper/AcceptanceReleasePointMapper.java"))
                .doesNotExist();
        assertThat(moduleRoot.resolve("src/main/resources/mapper/AcceptanceReleasePointMapper.xml")).doesNotExist();
        assertThat(moduleRoot.resolve("src/main/java/world/willfrog/agent/platform/childrun/ChildRunAcceptanceControls.java"))
                .doesNotExist();
        assertThat(moduleRoot.resolve("src/acceptance/java/world/willfrog/agent/platform/mapper/AcceptanceReleasePointMapper.java"))
                .isRegularFile();
        assertThat(moduleRoot.resolve("src/acceptance/resources/mapper/AcceptanceReleasePointMapper.xml")).isRegularFile();
        assertThat(moduleRoot.resolve("src/acceptance/java/world/willfrog/agent/platform/childrun/ChildRunAcceptanceControls.java"))
                .isRegularFile();
        try (var paths = Files.walk(moduleRoot.resolve("src/main"))) {
            assertThat(paths.filter(Files::isRegularFile)
                    .filter(SourceTreeHonestyContractTest::isTextSource)
                    .filter(SourceTreeHonestyContractTest::mentionsAcceptanceCode).toList())
                    .isEmpty();
        }
    }

    private static boolean isTextSource(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith(".java") || name.endsWith(".xml") || name.endsWith(".imports")
                || name.endsWith(".factories") || name.endsWith(".properties") || name.endsWith(".yml");
    }

    private static boolean mentionsAcceptanceCode(Path path) {
        try {
            String text = new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8);
            return text.contains("AcceptanceReleasePointMapper") || text.contains("ChildRunAcceptanceControls");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
