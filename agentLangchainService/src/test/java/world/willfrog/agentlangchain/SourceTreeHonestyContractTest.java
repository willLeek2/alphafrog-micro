package world.willfrog.agentlangchain;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SourceTreeHonestyContractTest {

    private final Path moduleRoot = Path.of(System.getProperty("user.dir"));

    @Test
    void mainSourceTree_shouldNotContainTrackedBackupSources() throws Exception {
        try (var paths = Files.walk(moduleRoot.resolve("src/main/java"))) {
            assertThat(paths.filter(path -> path.getFileName().toString().endsWith(".bak")).toList())
                    .isEmpty();
        }
    }

    @Test
    void pocDirectories_shouldDeclareNonProductionBoundary() {
        assertThat(moduleRoot.resolve("src/agentic-poc/README.md")).exists();
        assertThat(moduleRoot.resolve("src/subagent-poc/README.md")).exists();
    }

    @Test
    void acceptanceDirectory_shouldDeclareNonProductionBoundary() {
        assertThat(moduleRoot.resolve("src/acceptance/README.md")).exists();
        // 验收包的测试类只住在 src/acceptance/test-java：默认测试源码里不再有这个包，默认构建就不会执行它们。
        assertThat(moduleRoot.resolve("src/test/java/world/willfrog/agentlangchain/acceptance")).doesNotExist();
    }

    @Test
    void mainSourceTree_shouldNotContainAcceptanceCode() throws Exception {
        // 验收实现整包搬到了 src/acceptance/java：默认主源码里既没有这个包，也没有任何文件引用它。
        assertThat(moduleRoot.resolve("src/main/java/world/willfrog/agentlangchain/acceptance")).doesNotExist();
        assertThat(moduleRoot.resolve("src/main/java/world/willfrog/agentlangchain/tooljob/DurableToolJobFaultInjector.java"))
                .doesNotExist();
        assertThat(moduleRoot.resolve("src/acceptance/java/world/willfrog/agentlangchain/acceptance")).isDirectory();
        assertThat(moduleRoot.resolve("src/acceptance/java/world/willfrog/agentlangchain/tooljob/DurableToolJobFaultInjector.java"))
                .isRegularFile();
        try (var paths = Files.walk(moduleRoot.resolve("src/main"))) {
            assertThat(paths.filter(Files::isRegularFile)
                    .filter(SourceTreeHonestyContractTest::isTextSource)
                    .filter(SourceTreeHonestyContractTest::mentionsAcceptancePackage).toList())
                    .isEmpty();
        }
    }

    private static boolean isTextSource(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith(".java") || name.endsWith(".xml") || name.endsWith(".imports")
                || name.endsWith(".factories") || name.endsWith(".properties") || name.endsWith(".yml");
    }

    private static boolean mentionsAcceptancePackage(Path path) {
        try {
            return new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8)
                    .contains("world.willfrog.agentlangchain.acceptance.");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
