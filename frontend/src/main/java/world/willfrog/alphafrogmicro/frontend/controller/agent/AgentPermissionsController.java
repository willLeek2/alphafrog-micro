package world.willfrog.alphafrogmicro.frontend.controller.agent;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentAuthSupport;

import java.util.Map;

@RestController
@RequiredArgsConstructor
public class AgentPermissionsController {

    private final AgentAuthSupport authSupport;
    private final UserCapabilityResolver userCapabilityResolver;

    @GetMapping("/api/agent/permissions")
    public ResponseWrapper<Map<String, Object>> permissions(Authentication authentication) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        if (!caller.authenticated()) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        return ResponseWrapper.success(userCapabilityResolver.resolve(caller.user()).toPublicMap());
    }
}
