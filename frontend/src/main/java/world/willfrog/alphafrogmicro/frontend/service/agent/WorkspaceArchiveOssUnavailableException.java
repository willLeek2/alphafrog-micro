package world.willfrog.alphafrogmicro.frontend.service.agent;

/**
 * 对象存储密钥未配置、签发失败，或认证网关无法读取归档对象。
 */
public class WorkspaceArchiveOssUnavailableException extends RuntimeException {

    public WorkspaceArchiveOssUnavailableException(String message) {
        super(message);
    }
}
