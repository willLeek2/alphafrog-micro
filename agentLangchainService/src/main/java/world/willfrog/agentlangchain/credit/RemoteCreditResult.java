package world.willfrog.agentlangchain.credit;

record RemoteCreditResult(Kind kind, int remaining) {

    enum Kind {
        APPLIED,
        REPLAY,
        CONFLICT,
        INSUFFICIENT,
        UNREPRESENTABLE,
        NOT_FOUND
    }

    static RemoteCreditResult of(RemoteCreditCommit.Plan plan) {
        return new RemoteCreditResult(plan.kind(), plan.remaining());
    }
}
