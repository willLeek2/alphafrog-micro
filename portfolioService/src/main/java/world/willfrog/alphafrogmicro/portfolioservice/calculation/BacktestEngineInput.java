package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 严格回测引擎执行输入。当前只携带运行标识，完整冻结快照由后续版本接入。
 */
public record BacktestEngineInput(Long runId, String userId) {
}
