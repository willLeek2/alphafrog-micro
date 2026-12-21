package world.willfrog.alphafrogmicro.frontend.service;

import world.willfrog.alphafrogmicro.common.pojo.user.User;

import java.util.List;

/**
 * 一次管理后台请求解析出的身份、角色能力和入口范围。
 */
public record AdminConsoleAccess(
        User user,
        String roleKey,
        List<String> adminConsoleSections,
        boolean allowAdminWrite,
        boolean consoleEntry
) {

    public Long userId() {
        return user == null ? null : user.getUserId();
    }

    public String username() {
        return user == null ? "" : (user.getUsername() == null ? "" : user.getUsername());
    }

    public boolean hasSection(String section) {
        return section != null && adminConsoleSections != null && adminConsoleSections.contains(section);
    }
}
