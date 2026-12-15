package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

public class TiingoTransientException extends RuntimeException {

    public TiingoTransientException(String message, Throwable cause) {
        super(message, cause);
    }

    public TiingoTransientException(String message) {
        super(message);
    }
}
