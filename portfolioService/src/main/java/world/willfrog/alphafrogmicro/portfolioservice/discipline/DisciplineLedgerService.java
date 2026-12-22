package world.willfrog.alphafrogmicro.portfolioservice.discipline;

/**
 * 组合 02 把规则触发的买卖写进纪律分仓的唯一入口。与调用方在同一事务里（加入调用方的事务）。
 */
public interface DisciplineLedgerService {
    DisciplineExecutionResult executeOrders(DisciplineOrderCommand command);
}
