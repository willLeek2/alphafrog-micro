package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

public class TiingoRateLimitException extends RuntimeException {

    private final int status;

    public TiingoRateLimitException(int status) {
        super("Tiingo HTTP " + status);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }
}
