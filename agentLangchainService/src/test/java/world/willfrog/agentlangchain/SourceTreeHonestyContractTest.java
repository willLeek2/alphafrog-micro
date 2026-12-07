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
}
