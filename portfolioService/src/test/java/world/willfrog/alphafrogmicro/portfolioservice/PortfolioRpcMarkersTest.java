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

    @Test
    void roundTripsChineseThroughPercentEncodedPayload() {
        String encoded = PortfolioRpcMarkers.formatBizPayload(400, "组合名称不能为空");
        String[] payload = PortfolioRpcMarkers.parseBizPayload(encoded);
        assertNotNull(payload);
        assertEquals("400", payload[0]);
        assertEquals("组合名称不能为空", payload[1]);
        assertEquals("PF400 %E7%BB%84%E5%90%88%E5%90%8D%E7%A7%B0%E4%B8%8D%E8%83%BD%E4%B8%BA%E7%A9%BA", encoded);
    }

    @Test
    void decodesPercentEncodedPayloadInsideUnknownStatus() {
        String encoded = PortfolioRpcMarkers.formatBizPayload(409, "同名组合已存在");
        String[] payload = PortfolioRpcMarkers.parseBizPayload("UNKNOWN : " + encoded);
        assertNotNull(payload);
        assertEquals("409", payload[0]);
        assertEquals("同名组合已存在", payload[1]);
    }

    @Test
    void decodesDoublePercentEncodedPayloadFromGrpcMessage() {
        String once = PortfolioRpcMarkers.encodeUserMessage("外汇与加密货币不能记入自建组合");
        String twice = once.replace("%", "%25");
        String[] payload = PortfolioRpcMarkers.parseBizPayload("PF400 " + twice);
        assertNotNull(payload);
        assertEquals("外汇与加密货币不能记入自建组合", payload[1]);
    }

    @Test
    void roundTripsBusinessErrorCode() {
        String encoded = PortfolioRpcMarkers.formatBizPayload(409, "CONTENT_CHANGED", "估值已变化，请刷新后重新确认");
        String[] payload = PortfolioRpcMarkers.parseBizPayload(encoded);
        assertNotNull(payload);
        assertEquals("409", payload[0]);
        assertEquals("估值已变化，请刷新后重新确认", payload[1]);
        assertEquals("CONTENT_CHANGED", payload[2]);
    }
}
