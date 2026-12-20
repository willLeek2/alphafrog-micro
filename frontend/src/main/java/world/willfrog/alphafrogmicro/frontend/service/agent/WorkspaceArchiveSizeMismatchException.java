package world.willfrog.alphafrogmicro.frontend.service.agent;

/**
 * 对象存储返回的字节数与版本记录不一致，尚未开始向浏览器转发。
 */
public class WorkspaceArchiveSizeMismatchException extends RuntimeException {

    public WorkspaceArchiveSizeMismatchException(String message) {
        super(message);
    }
}
