package world.willfrog.alphafrogmicro.frontend.controller.agent;

import org.springframework.http.HttpHeaders;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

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
        String encoded = rfc5987Encode(name);
        String ascii = asciiFallbackName(name);
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    static String latin1SafeFilename(String filename) {
        String value = filename == null ? "" : filename;
        if (value.isEmpty() || isUsAsciiPrintable(value)) {
            return value;
        }
        return "UTF-8''" + rfc5987Encode(value);
    }

    static void setAttachment(HttpHeaders headers, String filename) {
        headers.set(HttpHeaders.CONTENT_DISPOSITION, attachmentHeader(filename));
    }

    static void setFilenameHeader(HttpHeaders headers, String filename) {
        headers.set("X-Artifact-Filename", latin1SafeFilename(filename));
    }

    private static String asciiFallbackName(String name) {
        if (isUsAsciiPrintable(name)) {
            return name.replace("\"", "").replace("\\", "");
        }
        String ext = asciiExtension(name);
        return ext.isEmpty() ? "artifact.bin" : "artifact" + ext;
    }

    private static String asciiExtension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".meta.json")) {
            return ".meta.json";
        }
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String base = slash >= 0 ? name.substring(slash + 1) : name;
        int dot = base.lastIndexOf('.');
        if (dot <= 0 || dot == base.length() - 1) {
            return "";
        }
        String ext = base.substring(dot);
        return isUsAsciiPrintable(ext) ? ext.toLowerCase(Locale.ROOT) : "";
    }

    private static String rfc5987Encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A");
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
