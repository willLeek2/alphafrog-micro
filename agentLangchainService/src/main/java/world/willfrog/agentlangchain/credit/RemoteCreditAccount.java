package world.willfrog.agentlangchain.credit;

interface RemoteCreditAccount {

    /**
     * 用户看到的剩余：积分总额减去已完成运行的已用金额。
     * 用户不存在时返回 0。
     */
    int readRemaining(long userId);

    /**
     * 在一次短事务里完成查回执、改积分总额、写成功记录。
     * 同一个防重复编号并发成功时，总额只变化一次。
     */
    RemoteCreditResult commit(RemoteCreditCommand command);
}
