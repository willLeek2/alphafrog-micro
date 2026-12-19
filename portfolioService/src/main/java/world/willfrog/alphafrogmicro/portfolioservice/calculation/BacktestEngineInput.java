package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 严格回测引擎执行输入。冻结 JSON 由生命周期从任务行读出后传入。
 */
public record BacktestEngineInput(Long runId, String userId, String frozenInputJson) {
}
