package world.willfrog.alphafrogmicro.portfolioservice;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class PortfolioRpcMarkersTest {

    @Test
    void readsBizCodeFromBarePrefix() {
        String[] payload = PortfolioRpcMarkers.parseBizPayload("PF400 组合名称不能为空");
        assertNotNull(payload);
        assertEquals("400", payload[0]);
        assertEquals("组合名称不能为空", payload[1]);
    }

    @Test
    void readsBizCodeFromUnknownStatusLine() {
        String[] payload = PortfolioRpcMarkers.parseBizPayload("UNKNOWN : PF409 同名组合已存在");
        assertNotNull(payload);
        assertEquals("409", payload[0]);
        assertEquals("同名组合已存在", payload[1]);
    }

    @Test
    void readsBizCodeFromExecutionExceptionWrapper() {
        String message = "java.util.concurrent.ExecutionException: "
                + "org.apache.dubbo.rpc.StatusRpcException: UNKNOWN : PF400 组合名称不能为空";
        String[] payload = PortfolioRpcMarkers.parseBizPayload(message);
        assertNotNull(payload);
        assertEquals("400", payload[0]);
        assertEquals("组合名称不能为空", payload[1]);
    }

    @Test
    void ignoresTimeoutTextThatOnlyContainsLettersPF() {
        assertNull(PortfolioRpcMarkers.parseBizPayload("Waiting provider 30s timeout, PF thread dump"));
    }
}
