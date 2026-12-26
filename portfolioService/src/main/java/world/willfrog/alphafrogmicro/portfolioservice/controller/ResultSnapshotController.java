package world.willfrog.alphafrogmicro.portfolioservice.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ResultSnapshotCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ResultSnapshotResponse;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.CreateResultSnapshotCommand;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.ResultSnapshotService;

@RestController
@RequestMapping("/api/portfolios")
public class ResultSnapshotController {
    private final ResultSnapshotService resultSnapshotService;

    public ResultSnapshotController(ResultSnapshotService resultSnapshotService) {
        this.resultSnapshotService = resultSnapshotService;
    }

    @PostMapping("/{id}/result-snapshots")
    public ResponseWrapper<ResultSnapshotResponse> create(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ResultSnapshotCreateRequest request) {
        ResultSnapshotCreateRequest body = request == null ? new ResultSnapshotCreateRequest() : request;
        return ResponseWrapper.success(resultSnapshotService.create(new CreateResultSnapshotCommand(
                portfolioId, userId, body.getDate(), body.getSilo(),
                body.getExpectedContentSha256(), idempotencyKey)));
    }

    @GetMapping("/{id}/result-snapshots")
    public ResponseWrapper<PageResult<ResultSnapshotResponse>> list(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return ResponseWrapper.success(resultSnapshotService.list(portfolioId, userId, page, size));
    }

    @GetMapping("/{id}/result-snapshots/{snapshotId}")
    public ResponseWrapper<ResultSnapshotResponse> get(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("snapshotId") Long snapshotId) {
        return ResponseWrapper.success(resultSnapshotService.get(portfolioId, userId, snapshotId));
    }
}
