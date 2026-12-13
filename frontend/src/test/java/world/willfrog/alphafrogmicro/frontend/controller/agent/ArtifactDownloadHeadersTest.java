package world.willfrog.alphafrogmicro.frontend.controller.agent;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArtifactDownloadHeadersTest {

    @Test
    void attachmentUsesRfc5987ForChineseFilename() {
        String header = ArtifactDownloadHeaders.attachmentHeader("分析图表_1.png");
        assertTrue(header.contains("filename*=UTF-8''"), header);
        assertTrue(header.contains("filename=\"artifact.png\""), header);
        assertTrue(header.contains("%E5%88%86%E6%9E%90"), header);
        for (int i = 0; i < header.length(); i++) {
            assertTrue(header.charAt(i) <= 0x7f, header);
        }
    }

    @Test
    void attachmentKeepsAsciiFilename() {
        String header = ArtifactDownloadHeaders.attachmentHeader("chart.png");
        assertTrue(header.contains("filename=\"chart.png\""), header);
        assertTrue(header.contains("filename*=UTF-8''chart.png"), header);
        assertEquals("chart.png", ArtifactDownloadHeaders.latin1SafeFilename("chart.png"));
    }

    @Test
    void filenameHeaderEncodesNonAsciiForLatin1Transports() {
        assertEquals(
                "UTF-8''%E5%88%86%E6%9E%90%E5%9B%BE%E8%A1%A8_1.png",
                ArtifactDownloadHeaders.latin1SafeFilename("分析图表_1.png"));
    }

    @Test
    void attachmentStripsBackslashFromAsciiFilename() {
        String header = ArtifactDownloadHeaders.attachmentHeader("weird\\");
        assertTrue(header.contains("filename=\"weird\""), header);
        assertTrue(header.contains("filename*=UTF-8''weird%5C"), header);
    }

    @Test
    void attachmentEncodesAsteriskInRfc5987Value() {
        String header = ArtifactDownloadHeaders.attachmentHeader("a*b.png");
        assertTrue(header.contains("filename*=UTF-8''a%2Ab.png"), header);
        assertTrue(header.contains("filename=\"a*b.png\""), header);
    }

    @Test
    void blankFilenameFallsBackToArtifactBin() {
        HttpHeaders headers = new HttpHeaders();
        ArtifactDownloadHeaders.setAttachment(headers, "  ");
        assertTrue(headers.getFirst(HttpHeaders.CONTENT_DISPOSITION).contains("artifact.bin"));
        ArtifactDownloadHeaders.setFilenameHeader(headers, "分析图表_1.png");
        assertEquals(
                "UTF-8''%E5%88%86%E6%9E%90%E5%9B%BE%E8%A1%A8_1.png",
                headers.getFirst("X-Artifact-Filename"));
    }
}
