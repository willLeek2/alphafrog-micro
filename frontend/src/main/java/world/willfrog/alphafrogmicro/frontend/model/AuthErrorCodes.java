package world.willfrog.alphafrogmicro.frontend.model;

/**
 * 个人端认证接口对外错误码。
 */
public final class AuthErrorCodes {

    public static final String INVALID_PARAMS = "AUTH_INVALID_PARAMS";
    public static final String INVALID_CREDENTIALS = "AUTH_INVALID_CREDENTIALS";
    public static final String ACCOUNT_DISABLED = "AUTH_ACCOUNT_DISABLED";
    public static final String ACCOUNT_LOCKED = "AUTH_ACCOUNT_LOCKED";
    public static final String RATE_LIMITED = "AUTH_RATE_LIMITED";
    public static final String WEAK_PASSWORD = "AUTH_WEAK_PASSWORD";
    public static final String RESET_TOKEN_INVALID = "AUTH_RESET_TOKEN_INVALID";
    public static final String RESET_FAILED = "AUTH_RESET_FAILED";
    public static final String USERNAME_EXISTS = "AUTH_USERNAME_EXISTS";
    public static final String EMAIL_EXISTS = "AUTH_EMAIL_EXISTS";
    public static final String INVITE_CODE_INVALID = "AUTH_INVITE_CODE_INVALID";
    public static final String INVITE_CODE_USED = "AUTH_INVITE_CODE_USED";
    public static final String INVITE_CODE_EXPIRED = "AUTH_INVITE_CODE_EXPIRED";
    public static final String UNAUTHORIZED = "AUTH_UNAUTHORIZED";
    public static final String FORBIDDEN = "AUTH_FORBIDDEN";
    public static final String SERVICE_UNAVAILABLE = "AUTH_SERVICE_UNAVAILABLE";
    public static final String REGISTER_FAILED = "AUTH_REGISTER_FAILED";
    public static final String ACCOUNT_EXISTS = "AUTH_ACCOUNT_EXISTS";

    public static final String POLICY_REPLACE = "REPLACE";
    public static final String POLICY_ALLOW_MULTI = "ALLOW_MULTI";

    private AuthErrorCodes() {
    }
}
