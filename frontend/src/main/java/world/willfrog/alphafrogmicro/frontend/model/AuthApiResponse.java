package world.willfrog.alphafrogmicro.frontend.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import lombok.Getter;

import java.util.Map;

/**
 * 个人端登录、注册、退出的统一 JSON 返回。
 * 登录成功时最外层保留 {@code token}，给尚未升级的登录页使用。
 */
@Getter
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"code", "message", "errorCode", "data", "token"})
public class AuthApiResponse {

    private final int code;
    private final String message;
    private final String errorCode;
    private final Map<String, Object> data;
    private final String token;

    public AuthApiResponse(int code, String message, String errorCode, Map<String, Object> data, String token) {
        this.code = code;
        this.message = message;
        this.errorCode = errorCode;
        this.data = data;
        this.token = token;
    }

    public static AuthApiResponse ok(String message, Map<String, Object> data) {
        return new AuthApiResponse(200, message, null, data, null);
    }

    public static AuthApiResponse loginOk(String message, Map<String, Object> data, String token) {
        return new AuthApiResponse(200, message, null, data, token);
    }

    public static AuthApiResponse error(int code, String errorCode, String message, Map<String, Object> data) {
        return new AuthApiResponse(code, message, errorCode, data, null);
    }
}
