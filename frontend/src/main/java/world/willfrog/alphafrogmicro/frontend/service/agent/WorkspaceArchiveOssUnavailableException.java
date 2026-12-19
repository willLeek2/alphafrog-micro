package world.willfrog.alphafrogmicro.frontend.service.agent;

/**
 * 对象存储密钥未配置或签发失败时，管理员阅读链接无法给出。
 */
public class WorkspaceArchiveOssUnavailableException extends RuntimeException {

    public WorkspaceArchiveOssUnavailableException(String message) {
        super(message);
    }
}
