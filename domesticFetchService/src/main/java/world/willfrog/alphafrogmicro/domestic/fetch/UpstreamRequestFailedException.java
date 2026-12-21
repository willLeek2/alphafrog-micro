package world.willfrog.alphafrogmicro.domestic.fetch;

/**
 * 上游请求失败时由抓取任务内部抛出，用来把原本会被吞成“成功 0 条”的失败暴露给消费端。
 * <p>具体的错误码/原文仍保存在 {@link FetchTaskContext#getLastUpstreamError()} 中，由消费端统一归类。</p>
 */
public class UpstreamRequestFailedException extends RuntimeException {

    public UpstreamRequestFailedException(String message) {
        super(message);
    }

    public UpstreamRequestFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
