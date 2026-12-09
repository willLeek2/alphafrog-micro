package world.willfrog.agentlangchain.credit;

import java.util.Optional;

interface RemoteCreditUserLookup {

    /** 用户编号能对上现有用户时返回编号，否则为空。 */
    Optional<Long> findExistingUserId(String userIdText);
}
