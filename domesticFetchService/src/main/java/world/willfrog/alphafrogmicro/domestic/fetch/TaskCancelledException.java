package world.willfrog.alphafrogmicro.domestic.fetch;

/**
 * 任务被取消（优雅终止或强制终止）时抛出。
 * 执行侧收到后上报 status=cancelled，已写入的数据保留。
 */
public class TaskCancelledException extends RuntimeException {

    private final boolean forced;

    public TaskCancelledException(String message) {
        this(message, false);
    }

    public TaskCancelledException(String message, boolean forced) {
        super(message);
        this.forced = forced;
    }

    public boolean isForced() {
        return forced;
    }
}
