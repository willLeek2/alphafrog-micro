package world.willfrog.agent.tools.market.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.ManifestWriter;
import world.willfrog.agent.tools.portfolio.PortfolioSiloSnapshotTools;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

/**
 * 这两个工具类各有两个构造函数。Spring 6.1 在未标注 {@code @Autowired} 时无法选定构造函数。
 */
class ExportAndSnapshotSpringConstructionTest {

    @Test
    void springCreatesExportAndSnapshotTools() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            context.registerBean(DatasetRegistry.class, () -> mock(DatasetRegistry.class));
            context.registerBean(ManifestWriter.class, () -> mock(ManifestWriter.class));
            context.register(MarketHistoryExportTools.class, PortfolioSiloSnapshotTools.class);
            context.refresh();

            assertNotNull(context.getBean(MarketHistoryExportTools.class));
            assertNotNull(context.getBean(PortfolioSiloSnapshotTools.class));
        }
    }
}
