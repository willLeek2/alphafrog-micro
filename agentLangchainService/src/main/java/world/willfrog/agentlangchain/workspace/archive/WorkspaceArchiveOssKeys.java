package world.willfrog.agentlangchain.workspace.archive;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 沙箱工作区归档对象键只允许落在 {@code alphafrog-sandbox-v1/} 下。
 *
 * <p>前缀带尾斜杠，避免 {@code alphafrog-sandbox-v1-evil/...} 被当成合法路径。
 * 含 {@code ..} 的路径一律拒绝：文件名本身带 {@code ..} 的合法对象也会被拒绝，
 * 换来的是不依赖各对象存储实现路径规范化的差异。</p>
 */
final class WorkspaceArchiveOssKeys {

    static final String ALLOWED_PREFIX = "alphafrog-sandbox-v1/";

    private static final Logger log = LoggerFactory.getLogger(WorkspaceArchiveOssKeys.class);

    private WorkspaceArchiveOssKeys() {
    }

    static void requireAllowed(String objectKey) {
        if (objectKey == null || objectKey.isBlank()
                || objectKey.startsWith("/")
                || !objectKey.startsWith(ALLOWED_PREFIX)
                || objectKey.contains("..")) {
            log.error("拒绝越出 {} 前缀的归档对象路径: {}", ALLOWED_PREFIX, objectKey);
            throw new IllegalArgumentException(
                    "只允许操作 " + ALLOWED_PREFIX + " 下的对象，且路径不得包含 ..");
        }
    }
}
