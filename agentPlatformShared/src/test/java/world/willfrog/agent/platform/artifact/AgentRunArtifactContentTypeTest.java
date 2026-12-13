package world.willfrog.agent.platform.artifact;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRunArtifactContentTypeTest {

    @ParameterizedTest
    @CsvSource({
            "plot.PNG, image/png",
            "photo.jpg, image/jpeg",
            "photo.JPEG, image/jpeg",
            "chart.svg, image/svg+xml",
            "script.py, text/x-python",
            "notes.md, text/markdown",
            "readme.TXT, text/plain",
            "report.pdf, application/pdf",
            "table.csv, text/csv",
            "payload.json, application/json",
            "book.xlsx, application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "blob.bin, application/octet-stream"
    })
    void mapsLowercasedExtensionsIncludingImagesAndDocuments(String filename, String contentType) {
        assertThat(AgentRunArtifact.contentTypeForFilename(filename)).isEqualTo(contentType);
    }

    @Test
    void nullFilenameIsGenericBinary() {
        assertThat(AgentRunArtifact.contentTypeForFilename(null))
                .isEqualTo("application/octet-stream");
    }
}
