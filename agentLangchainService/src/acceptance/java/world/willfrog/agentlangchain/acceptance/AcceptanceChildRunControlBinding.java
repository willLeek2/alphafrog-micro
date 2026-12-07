package world.willfrog.agentlangchain.acceptance;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.childrun.ChildRunAcceptanceControls;
import world.willfrog.agent.platform.childrun.ChildRunBinding;
import world.willfrog.agent.platform.childrun.ChildRunControlBinding;
import world.willfrog.agent.platform.childrun.ChildRunMemberIdentity;

import java.util.List;
import java.util.Optional;

/**
 * 验收构建里真正解析父请求绑定的实现。
 *
 * <p>普通构建不会编译这个类，平台侧的自动配置注册一个永远返回空的默认实现。这里只是把
 * {@link ChildRunAcceptanceControls} 的解析接到中立接口上，解析规则本身仍在那一个地方。</p>
 */
@Component
public class AcceptanceChildRunControlBinding implements ChildRunControlBinding {

    @Override
    public List<ChildRunBinding> parse(JsonNode context) {
        return ChildRunAcceptanceControls.parse(context);
    }

    @Override
    public Optional<String> controlIdFor(JsonNode context, ChildRunMemberIdentity member) {
        return ChildRunAcceptanceControls.controlFor(context, member);
    }
}
