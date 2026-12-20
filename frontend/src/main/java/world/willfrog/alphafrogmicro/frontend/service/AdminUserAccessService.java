package world.willfrog.alphafrogmicro.frontend.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminOperationAuditService;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

/**
 * 管理员身份、启用状态、入口范围和角色能力的统一检查。
 *
 * <p>身份仍以 {@code user_type == 1127} 为准；账号必须 {@code status == ACTIVE}（空状态视为未启用）。
 * 可见板块和写权限来自库里的 {@code role_key} 加角色目录。入口按请求路径前缀
 * {@code /admin/console} 识别，不额外加请求头或独立令牌。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdminUserAccessService {

    private static final int ADMIN_USER_TYPE = 1127;
    private static final String STATUS_ACTIVE = "ACTIVE";

    private final UserDao userDao;
    private final UserCapabilityResolver userCapabilityResolver;
    private final AdminOperationAuditService adminOperationAuditService;

    public int updateRoleAndOverrides(Long userId, String roleKey, String permissionOverridesJson) {
        return userDao.updateRoleAndOverridesByUserId(userId, roleKey, permissionOverridesJson);
    }

    public boolean isActiveAdmin(Authentication authentication) {
        try {
            resolveAdminAccess(authentication);
            return true;
        } catch (AdminAccessDeniedException e) {
            return false;
        }
    }

    public AdminConsoleAccess resolveAdminAccess(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw AdminAccessDeniedException.forbidden();
        }
        List<User> users = userDao.getUserByUsername(authentication.getName());
        if (users == null || users.isEmpty()) {
            throw AdminAccessDeniedException.forbidden();
        }
        User user = users.get(0);
        Integer userType = user.getUserType();
        if (userType == null || userType != ADMIN_USER_TYPE) {
            throw AdminAccessDeniedException.forbidden();
        }
        if (!isStatusActive(user.getStatus())) {
            throw AdminAccessDeniedException.forbidden();
        }
        UserCapabilities capabilities = userCapabilityResolver.resolve(user);
        List<String> sections = capabilities.adminConsoleSections();
        return new AdminConsoleAccess(
                user,
                capabilities.roleKey(),
                sections,
                capabilities.allowAdminWrite(),
                AdminOperationAuditService.isConsoleEntry()
        );
    }

    public AdminConsoleAccess requireAdminWrite(Authentication authentication) {
        AdminConsoleAccess access;
        try {
            access = resolveAdminAccess(authentication);
        } catch (AdminAccessDeniedException e) {
            throw e;
        }
        if (access.consoleEntry() || !access.allowAdminWrite()) {
            recordWriteDenied(access);
            throw AdminAccessDeniedException.writeDenied();
        }
        return access;
    }

    /**
     * 统一入口上仍允许写的接口使用：只检查写权限，不因为请求走了统一入口路径而拒绝。
     */
    public AdminConsoleAccess requireAdminWritePermission(Authentication authentication) {
        AdminConsoleAccess access;
        try {
            access = resolveAdminAccess(authentication);
        } catch (AdminAccessDeniedException e) {
            throw e;
        }
        if (!access.allowAdminWrite()) {
            recordWriteDenied(access);
            throw AdminAccessDeniedException.writeDenied();
        }
        return access;
    }

    public void auditReadDenied(AdminConsoleAccess access) {
        if (access != null) {
            recordReadDenied(access);
        }
    }

    public AdminConsoleAccess requireConsoleRead(Authentication authentication, String section) {
        AdminConsoleAccess access = resolveAdminAccess(authentication);
        String required = section == null || section.isBlank()
                ? RoleCapabilityDefaults.SECTION_FETCH_TASK
                : section;
        if (!access.hasSection(required)) {
            recordReadDenied(access);
            throw AdminAccessDeniedException.consoleAccessDenied();
        }
        return access;
    }

    public static boolean isStatusActive(String status) {
        return status != null && STATUS_ACTIVE.equalsIgnoreCase(status.trim());
    }

    private void recordWriteDenied(AdminConsoleAccess access) {
        try {
            AdminWriteActionMapper.MappedAction mapped = AdminWriteActionMapper.fromRequest(currentRequest());
            adminOperationAuditService.recordWriteDenied(
                    access.user(),
                    mapped.intendedAction(),
                    mapped.targetType(),
                    mapped.targetId());
        } catch (Exception e) {
            log.error("写入被拒绝的写操作审计失败 username={}", access.username(), e);
        }
    }

    private void recordReadDenied(AdminConsoleAccess access) {
        try {
            AdminWriteActionMapper.MappedAction mapped = AdminWriteActionMapper.fromRequest(currentRequest());
            adminOperationAuditService.recordReadDenied(
                    access.user(),
                    mapped.intendedAction(),
                    mapped.targetType(),
                    mapped.targetId());
        } catch (Exception e) {
            log.error("写入被拒绝的读操作审计失败 username={}", access.username(), e);
        }
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servletAttributes) {
            return servletAttributes.getRequest();
        }
        return null;
    }
}
