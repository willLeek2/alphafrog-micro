package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 第二阶段删除本地提示词文件后，两处 prompts 目录不再保存正文。 */
class PromptProjectionConsistencyTest {

    @Test
    void deletedPromptTrees_shouldContainNoRegularFiles() throws Exception {
        Path root = repositoryRoot();
        assertEquals(List.of(), regularFiles(root.resolve("agentPlatformShared/src/main/resources/prompts")));
        assertEquals(List.of(), regularFiles(root.resolve("agentLangchainService/config/prompts")));
    }

    @Test
    void batchList_shouldRemainTheCommittedAuthority() throws Exception {
        Path batch = repositoryRoot().resolve("agentPlatformShared/src/test/resources")
                .resolve(PromptStage2BatchCatalog.RESOURCE_PATH);
        assertTrue(Files.isRegularFile(batch), "仓库批次清单必须保留");
        assertTrue(Files.size(batch) > 0);
        Path runtime = repositoryRoot().resolve("agentPlatformShared/src/main/resources")
                .resolve(PromptStage2BatchCatalog.RESOURCE_PATH);
        assertTrue(Files.notExists(runtime), "运行时程序包不得携带批次清单");
    }

    private static List<Path> regularFiles(Path root) throws IOException {
        if (!Files.exists(root)) {
            return List.of();
        }
        try (var stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isDirectory(current.resolve("agentPlatformShared"))
                    && Files.isDirectory(current.resolve("agentLangchainService"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到仓库根目录");
    }
}
