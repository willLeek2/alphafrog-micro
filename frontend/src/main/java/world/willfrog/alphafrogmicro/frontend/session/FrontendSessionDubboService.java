package world.willfrog.alphafrogmicro.frontend.session;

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
 * 登录状态按令牌里的会话编号和账号版本号核对，已注销或已被新登录顶替的凭证视为登录已结束。
 * 账号是否可用走 {@link AuthService#isUserActive(User)}，空状态按该方法视为可用。</p>
 */
@Slf4j
@DubboService(group = "frontend", protocol = "tri")
public class FrontendSessionDubboService extends DubboFrontendSessionServiceTriple.FrontendSessionServiceImplBase {

    private final AuthService authService;

    public FrontendSessionDubboService(AuthService authService) {
        this.authService = authService;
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
        AuthService.ParsedAccess parsed = authService.parseAccessToken(token, false);
        if (parsed == null || !parsed.signatureValid() || parsed.expired() || parsed.username() == null) {
            return rejected("登录凭证无效或已过期");
        }
        if (!authService.isAccessTokenAccepted(parsed)) {
            return rejected("登录已结束");
        }
        User user = authService.getUserByUsername(parsed.username());
        if (user == null || user.getUserId() == null || !authService.isUserActive(user)) {
            return rejected("账号已停用");
        }
        return ValidateUserSessionResponse.newBuilder()
                .setValid(true)
                .setUserId(Long.toString(user.getUserId()))
                .setMessage("")
                .build();
    }

    private static ValidateUserSessionResponse rejected(String message) {
        return ValidateUserSessionResponse.newBuilder()
                .setValid(false)
                .setUserId("")
                .setMessage(message)
                .build();
    }
}
