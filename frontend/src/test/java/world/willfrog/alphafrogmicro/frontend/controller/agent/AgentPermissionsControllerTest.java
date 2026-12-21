package world.willfrog.alphafrogmicro.frontend.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentAuthSupport;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentPermissionsControllerTest {

    @Test
    void returnsPublicCapabilitiesForCurrentUser() {
        AuthService authService = mock(AuthService.class);
        Authentication authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("user");
        User user = new User();
        user.setUserId(3L);
        user.setUserType(1);
        user.setRoleKey("strategy_backtest");
        when(authService.getUserByUsername("user")).thenReturn(user);

        AgentPermissionsController controller = new AgentPermissionsController(
                new AgentAuthSupport(authService), liveResolver());
        var response = controller.permissions(authentication);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        Map<String, Object> data = response.getData();
        assertEquals("strategy_backtest", data.get("roleKey"));
        assertEquals(false, data.get("allowCustomProvider"));
        assertFalse(((java.util.List<?>) data.get("allowedTools")).isEmpty());
    }

    @SuppressWarnings("unchecked")
    private static UserCapabilityResolver liveResolver() {
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return new UserCapabilityResolver(new ObjectMapper(), provider, true, "");
    }
}
