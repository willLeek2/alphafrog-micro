package world.willfrog.agentlangchain.credit;

import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;

@Service
@ConditionalOnExpression("${agent.langchain.provider.enabled:false}")
public class UserDaoRemoteCreditUserLookup implements RemoteCreditUserLookup {

    private final UserDao userDao;

    public UserDaoRemoteCreditUserLookup(UserDao userDao) {
        this.userDao = userDao;
    }

    @Override
    public Optional<Long> findExistingUserId(String userIdText) {
        Optional<Long> parsed = RemoteCreditUserIds.parse(userIdText);
        if (parsed.isEmpty()) {
            return Optional.empty();
        }
        User user = userDao.getUserById(parsed.get());
        if (user == null || user.getUserId() == null) {
            return Optional.empty();
        }
        return Optional.of(user.getUserId());
    }
}
