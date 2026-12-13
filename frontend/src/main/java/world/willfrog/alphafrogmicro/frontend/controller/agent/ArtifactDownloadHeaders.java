package world.willfrog.alphafrogmicro.frontend.controller.agent;

import org.springframework.http.HttpHeaders;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 下载响应头。Tomcat 按 ISO-8859-1 写头，中文文件名必须走 RFC 5987，否则会变成问号。
 */
final class ArtifactDownloadHeaders {

    private ArtifactDownloadHeaders() {
    }

    static String safeFilename(String filename) {
        return filename == null || filename.isBlank() ? "artifact.bin" : filename;
    }

    static String attachmentHeader(String filename) {
        String name = safeFilename(filename);
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        String ascii = isUsAsciiPrintable(name) ? name.replace("\"", "") : "artifact.bin";
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    static String latin1SafeFilename(String filename) {
        String value = filename == null ? "" : filename;
        if (value.isEmpty() || isUsAsciiPrintable(value)) {
            return value;
        }
        return "UTF-8''" + URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static void setAttachment(HttpHeaders headers, String filename) {
        headers.set(HttpHeaders.CONTENT_DISPOSITION, attachmentHeader(filename));
    }

    static void setFilenameHeader(HttpHeaders headers, String filename) {
        headers.set("X-Artifact-Filename", latin1SafeFilename(filename));
    }

    private static boolean isUsAsciiPrintable(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }
}
