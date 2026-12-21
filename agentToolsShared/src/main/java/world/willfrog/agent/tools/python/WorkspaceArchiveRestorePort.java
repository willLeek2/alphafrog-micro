package world.willfrog.agent.tools.python;

import world.willfrog.agent.platform.entity.AgentRun;

/**
 * 同一次运行只恢复一次归档目录。编排侧签发只读短期链接，沙箱解包。
 */
public interface WorkspaceArchiveRestorePort {

    void restoreIfNeeded(AgentRun run, String workspaceId, String workspaceGeneration);
}
