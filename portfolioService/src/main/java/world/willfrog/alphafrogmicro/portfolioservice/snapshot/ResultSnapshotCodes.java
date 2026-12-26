package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

public final class ResultSnapshotCodes {
    public static final String CATEGORY_MANUAL_TRADE_VALUATION = "MANUAL_TRADE_VALUATION";
    public static final String KIND_POINT_IN_TIME = "POINT_IN_TIME";

    public static final String STATUS_AVAILABLE = "AVAILABLE";
    public static final String STATUS_SUPERSEDED = "SUPERSEDED";
    public static final String STATUS_EXPIRED = "EXPIRED";
    public static final String STATUS_ARCHIVED = "ARCHIVED";

    public static final String REASON_SNAPSHOT_CREATED = "SNAPSHOT_CREATED";
    public static final String REASON_SAME_INPUT_HASH = "SAME_INPUT_HASH";
    public static final String REASON_INPUT_HASH_CHANGED = "INPUT_HASH_CHANGED";

    public static final String ERROR_ARCHIVED_PORTFOLIO_READONLY = "ARCHIVED_PORTFOLIO_READONLY";
    public static final String ERROR_IDEMPOTENCY_KEY_CONFLICT = "IDEMPOTENCY_KEY_CONFLICT";
    public static final String ERROR_PLEASE_RETRY = "PLEASE_RETRY";
    public static final String ERROR_SNAPSHOT_NOT_FOUND = "SNAPSHOT_NOT_FOUND";
    public static final String ERROR_CONTENT_HASH_MISMATCH = "CONTENT_HASH_MISMATCH";
    public static final String ERROR_CONTENT_CHANGED = "CONTENT_CHANGED";

    public static String versionChainId(Long portfolioId) {
        return portfolioId + ":" + CATEGORY_MANUAL_TRADE_VALUATION + ":" + KIND_POINT_IN_TIME + ":MANUAL";
    }

    private ResultSnapshotCodes() {
    }
}
