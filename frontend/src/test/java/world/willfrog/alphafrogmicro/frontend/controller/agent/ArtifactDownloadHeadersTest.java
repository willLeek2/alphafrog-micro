package world.willfrog.alphafrogmicro.frontend.controller.agent;

import org.junit.jupiter.api.Test;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArtifactDownloadHeadersTest {

    @Test
    void attachmentUsesRfc5987ForChineseFilename() {
        ContentDisposition disposition = ArtifactDownloadHeaders.attachment("分析图表_1.png");
        String header = disposition.toString();
        assertTrue(header.contains("filename*="), header);
        assertTrue(header.contains("UTF-8''"), header);
        assertTrue(header.contains("%E5%88%86%E6%9E%90"), header);
        for (int i = 0; i < header.length(); i++) {
            assertTrue(header.charAt(i) <= 0x7f, header);
        }
    }

    @Test
    void attachmentKeepsAsciiFilename() {
        ContentDisposition disposition = ArtifactDownloadHeaders.attachment("chart.png");
        assertTrue(disposition.toString().contains("chart.png"));
        assertEquals("chart.png", ArtifactDownloadHeaders.latin1SafeFilename("chart.png"));
    }

    @Test
    void filenameHeaderEncodesNonAsciiForLatin1Transports() {
        assertEquals(
                "UTF-8''%E5%88%86%E6%9E%90%E5%9B%BE%E8%A1%A8_1.png",
                ArtifactDownloadHeaders.latin1SafeFilename("分析图表_1.png"));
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
        assertEquals(StandardCharsets.UTF_8, headers.getContentDisposition().getCharset());
    }
}
