package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

public record CreateResultSnapshotCommand(
        Long portfolioId,
        String userId,
        String valuationDate,
        String silo,
        String expectedContentSha256,
        String idempotencyKey
) {
}
