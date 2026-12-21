package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import java.nio.charset.StandardCharsets;

public record TiingoHttpResponse(int status, byte[] body) {

    public TiingoHttpResponse {
        body = body == null ? new byte[0] : body;
    }

    public String bodyUtf8() {
        return new String(body, StandardCharsets.UTF_8);
    }

    public int byteCount() {
        return body.length;
    }

    public boolean isOk() {
        return status == 200;
    }
}
