package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioInputVersionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.ResultSnapshotStatusLogMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

class ResultSnapshotWriterContextTest {

    @Test
    void springSelectsSevenArgumentConstructor() {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(PortfolioMapper.class, () -> mock(PortfolioMapper.class));
        ctx.registerBean(ValuationService.class, () -> mock(ValuationService.class));
        ctx.registerBean(ResultSnapshotMapper.class, () -> mock(ResultSnapshotMapper.class));
        ctx.registerBean(ResultSnapshotStatusLogMapper.class, () -> mock(ResultSnapshotStatusLogMapper.class));
        ctx.registerBean(PortfolioInputVersionMapper.class, () -> mock(PortfolioInputVersionMapper.class));
        ctx.registerBean(ResultSnapshotAssembler.class, () -> mock(ResultSnapshotAssembler.class));
        ctx.registerBean(ResultSnapshotFreezeSupport.class, () -> mock(ResultSnapshotFreezeSupport.class));
        ctx.register(ResultSnapshotWriter.class);
        ctx.refresh();
        try {
            assertNotNull(ctx.getBean(ResultSnapshotWriter.class));
        } finally {
            ctx.close();
        }
    }
}
