package world.willfrog.alphafrogmicro.portfolioservice.controller;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineExecutionResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineLedgerService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineOrderCommand;

/**
 * 规则写入纪律分仓的测试入口，只在测试泳道里存在：部署控制器只给泳道内的服务实例注入
 * AF_LANE_TRAFFIC_SCOPE_ID，主测试环境和生产都不注入，所以这个控制器在那些环境里不会装配。
 * 它挂在组合服务自己的 HTTP 端口上，不经过对外网关；组合 02 的真实调用是进程内直接调用
 * DisciplineLedgerService，不走这里。泳道验收时用它发真实的规则买卖请求，核对纪律分仓的写入。
 */
@RestController
@RequestMapping("/internal/portfolios")
@ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${AF_LANE_TRAFFIC_SCOPE_ID:}')")
public class DisciplineLedgerInternalController {

    private final DisciplineLedgerService ledgerService;

    public DisciplineLedgerInternalController(DisciplineLedgerService ledgerService) {
        this.ledgerService = ledgerService;
    }

    /** 一次规则检查要写入纪律分仓的指令集合；组合编号取自地址，用户编号取自请求头 X-User-Id。 */
    @PostMapping("/{id}/discipline-orders")
    public ResponseWrapper<DisciplineExecutionResult> executeOrders(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @RequestBody DisciplineOrderCommand command) {
        DisciplineOrderCommand scoped = new DisciplineOrderCommand(portfolioId, userId, command.silo(),
                command.checkBatchId(), command.triggerEventId(), command.ruleId(), command.ruleVersion(),
                command.orders());
        return ResponseWrapper.success(ledgerService.executeOrders(scoped));
    }
}
