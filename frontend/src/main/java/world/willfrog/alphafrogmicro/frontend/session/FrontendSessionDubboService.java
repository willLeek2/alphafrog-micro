package world.willfrog.alphafrogmicro.frontend.session;

import io.jsonwebtoken.Jwts;
import javax.crypto.SecretKey;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.idl.DubboFrontendSessionServiceTriple;
import world.willfrog.alphafrogmicro.frontend.idl.ValidateUserSessionRequest;
import world.willfrog.alphafrogmicro.frontend.idl.ValidateUserSessionResponse;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;

/**
 * 给其他服务核对网站登录凭证。
 *
 * <p>空凭证、签名失败或过期、登录状态已经结束、账号停用，各自返回固定说明。
 * 登录状态仍读 {@link AuthService#checkIfLoggedIn(String)}，键是 {@code login_status:} 加用户名。
 * 账号是否可用走 {@link AuthService#isUserActive(User)}，空状态按该方法视为可用。</p>
 */
@Slf4j
@DubboService(group = "frontend", protocol = "tri")
public class FrontendSessionDubboService extends DubboFrontendSessionServiceTriple.FrontendSessionServiceImplBase {

    private final AuthService authService;
    private final SecretKey secretKey;

    public FrontendSessionDubboService(AuthService authService, SecretKey secretKey) {
        this.authService = authService;
        this.secretKey = secretKey;
    }

    @Override
    public ValidateUserSessionResponse validateUserSession(ValidateUserSessionRequest request) {
        String token = request == null ? "" : request.getSessionToken();
        ValidateUserSessionResponse response = evaluate(token);
        log.debug("会话校验结果: valid={} message={}", response.getValid(), response.getMessage());
        return response;
    }

    private ValidateUserSessionResponse evaluate(String token) {
        if (token == null || token.isEmpty()) {
            return rejected("登录凭证为空");
        }
        String username = subjectOf(token);
        if (username == null) {
            return rejected("登录凭证无效或已过期");
        }
        if (!authService.checkIfLoggedIn(username)) {
            return rejected("登录已结束");
        }
        User user = authService.getUserByUsername(username);
        if (user == null || user.getUserId() == null || !authService.isUserActive(user)) {
            return rejected("账号已停用");
        }
        return ValidateUserSessionResponse.newBuilder()
                .setValid(true)
                .setUserId(Long.toString(user.getUserId()))
                .setMessage("")
                .build();
    }

    private String subjectOf(String token) {
        try {
            String subject = Jwts.parser()
                    .verifyWith(secretKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload()
                    .getSubject();
            if (subject == null || subject.isBlank()) {
                return null;
            }
            return subject;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static ValidateUserSessionResponse rejected(String message) {
        return ValidateUserSessionResponse.newBuilder()
                .setValid(false)
                .setUserId("")
                .setMessage(message)
                .build();
    }
}
