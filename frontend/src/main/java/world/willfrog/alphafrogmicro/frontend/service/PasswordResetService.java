package world.willfrog.alphafrogmicro.frontend.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;
import world.willfrog.alphafrogmicro.frontend.util.PasswordResetTokens;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 找回密码主流程：找回申请、令牌预检、重置密码。
 * <p>
 * 对外统一返回结构体，不向调用方暴露账号是否存在、是否处于冷却期或达到每日上限。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PasswordResetService {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

    private static final String PASSWORD_RESET_PREFIX = "password_reset:";
    private static final String PASSWORD_RESET_USER_PREFIX = "password_reset_user:";
    private static final String COOLDOWN_PREFIX = "password_reset_cooldown:";
    private static final String DAILY_PREFIX = "password_reset_daily:";

    private static final String DUMMY_DAILY_KEY = "password_reset_dummy:daily";
    private static final String DUMMY_COOLDOWN_KEY = "password_reset_dummy:cooldown";
    private static final String DUMMY_POINTER_KEY = "password_reset_dummy:pointer";
    private static final String DUMMY_DIGEST_KEY = "password_reset_dummy:digest";

    private static final long DAILY_TTL_SECONDS = 24L * 60L * 60L;
    private static final long DUMMY_TTL_SECONDS = 60L;
    private static final long RESERVE_ALLOWED = 0L;
    private static final long RESERVE_COOLDOWN = -1L;
    private static final long RESERVE_DAILY_LIMIT = -2L;
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final DefaultRedisScript<String> CONSUME_TOKEN_SCRIPT = new DefaultRedisScript<>(
            "local v = redis.call('GET', KEYS[1]); if v then redis.call('DEL', KEYS[1]) end; return v",
            String.class);
    private static final DefaultRedisScript<Long> RESERVE_SEND_QUOTA_SCRIPT = new DefaultRedisScript<>(
            String.join("\n",
                    "if redis.call('EXISTS', KEYS[1]) == 1 then return -1 end",
                    "local dailyValue = redis.call('GET', KEYS[2])",
                    "local count = 0",
                    "if dailyValue then count = tonumber(dailyValue) or 0 end",
                    "if count >= tonumber(ARGV[2]) then return -2 end",
                    "redis.call('SET', KEYS[1], '1', 'EX', tonumber(ARGV[1]))",
                    "local newCount = redis.call('INCR', KEYS[2])",
                    "local ttl = redis.call('TTL', KEYS[2])",
                    "if newCount == 1 or ttl < 0 then redis.call('EXPIRE', KEYS[2], tonumber(ARGV[3])) end",
                    "return 0"),
            Long.class);

    private final UserDao userDao;
    private final AuthService authService;
    private final PasswordEncoder passwordEncoder;
    private final StringRedisTemplate stringRedisTemplate;
    private final PasswordResetProperties properties;
    private final PasswordResetRateLimiter rateLimiter;
    private final PasswordResetMailService mailService;

    public enum ForgotStatus {
        OK, RATE_LIMITED, SERVICE_UNAVAILABLE
    }

    public record ForgotResult(ForgotStatus status, long retryAfterSeconds, int cooldownSeconds) {
    }

    public enum VerifyStatus {
        OK, RATE_LIMITED, SERVICE_UNAVAILABLE
    }

    public record VerifyResult(VerifyStatus status, boolean valid, long retryAfterSeconds) {
    }

    public enum ResetStatus {
        SUCCESS, WEAK_PASSWORD, INVALID_TOKEN, SERVICE_UNAVAILABLE, SESSION_UNAVAILABLE, FAILED
    }

    public record ResetResult(ResetStatus status) {
    }

    public ForgotResult forgotPassword(String usernameOrEmail, String clientIp) {
        int configuredCooldownSeconds = cooldownSeconds();
        PasswordResetRateLimiter.RateLimitResult limitResult = rateLimiter.checkForgot(clientIp);
        if (limitResult == null || limitResult.unavailable()) {
            return new ForgotResult(ForgotStatus.SERVICE_UNAVAILABLE, 0L, configuredCooldownSeconds);
        }
        if (!limitResult.allowed()) {
            return new ForgotResult(ForgotStatus.RATE_LIMITED, limitResult.retryAfterSeconds(),
                    configuredCooldownSeconds);
        }

        String input = usernameOrEmail == null ? "" : usernameOrEmail.trim();
        if (!properties.isEnabled()) {
            log.debug("Password reset disabled: forgot-password skipped for account={}", maskInput(input));
            return new ForgotResult(ForgotStatus.OK, 0L, configuredCooldownSeconds);
        }

        boolean emailInput = input.indexOf('@') >= 0;
        User user = null;
        try {
            user = findAccount(input, emailInput);
        } catch (RuntimeException e) {
            log.warn("Password reset account lookup failed: account={}, status=SKIPPED, exception={}",
                    maskInput(input), e.getClass().getName());
        }
        String maskedAccount = maskedAccountFor(user, input);
        String accountEmail = user == null ? null : trimToNull(user.getEmail());
        String maskedEmail = accountEmail == null ? "n/a" : PasswordResetTokens.maskEmail(accountEmail);
        boolean eligible = user != null && user.getUserId() != null && isAccountActive(user)
                && isValidEmail(accountEmail);
        if (!eligible) {
            runDummyReservation();
            runDummyWriteOps();
            logSkip(maskedAccount, maskedEmail, "n/a", "account_ineligible");
            submitSkippedResetMail(null, maskedAccount, maskedEmail, "n/a");
            return new ForgotResult(ForgotStatus.OK, 0L, configuredCooldownSeconds);
        }

        String recipientEmail = accountEmail;
        String userIdText = String.valueOf(user.getUserId());
        String dailyKey = DAILY_PREFIX + userIdText + ":" + utcDatePart();
        String cooldownKey = COOLDOWN_PREFIX + userIdText;
        String hashPrefix = "n/a";
        try {
            Long reservation = stringRedisTemplate.execute(RESERVE_SEND_QUOTA_SCRIPT,
                    List.of(cooldownKey, dailyKey),
                    String.valueOf(configuredCooldownSeconds),
                    String.valueOf(properties.getDailyLimit()),
                    String.valueOf(DAILY_TTL_SECONDS));
            if (reservation != null && (reservation == RESERVE_COOLDOWN || reservation == RESERVE_DAILY_LIMIT)) {
                runDummyWriteOps();
                logSkip(maskedAccount, maskedEmail, "n/a",
                        reservation == RESERVE_COOLDOWN ? "cooldown" : "daily_limit");
                submitSkippedResetMail(recipientEmail, maskedAccount, maskedEmail, "n/a");
                return new ForgotResult(ForgotStatus.OK, 0L, configuredCooldownSeconds);
            }
            if (reservation == null || reservation != RESERVE_ALLOWED) {
                throw new IllegalStateException("unexpected quota reservation result: " + reservation);
            }

            String rawToken = PasswordResetTokens.generateToken();
            String digest = PasswordResetTokens.sha256Hex(rawToken);
            hashPrefix = digest.substring(0, 8);
            String digestKey = PASSWORD_RESET_PREFIX + digest;
            String pointerKey = PASSWORD_RESET_USER_PREFIX + userIdText;
            String oldDigest = stringRedisTemplate.opsForValue().get(pointerKey);
            if (StringUtils.hasText(oldDigest)) {
                stringRedisTemplate.delete(PASSWORD_RESET_PREFIX + oldDigest);
            }
            long tokenTtlMinutes = Math.max(1, properties.getTokenTtlMinutes());
            stringRedisTemplate.opsForValue().set(digestKey, userIdText, tokenTtlMinutes, TimeUnit.MINUTES);
            stringRedisTemplate.opsForValue().set(pointerKey, digest, tokenTtlMinutes, TimeUnit.MINUTES);

            PasswordResetMailService.PasswordResetMailTask task =
                    new PasswordResetMailService.PasswordResetMailTask(
                            true, recipientEmail, rawToken, maskedAccount, hashPrefix);
            submitResetMail(task, maskedAccount, maskedEmail, hashPrefix);
            return new ForgotResult(ForgotStatus.OK, 0L, configuredCooldownSeconds);
        } catch (Exception e) {
            log.warn("Password reset skipped due to store exception: account={}, email={}, hashPrefix={}, "
                            + "status=SKIPPED, exception={}",
                    maskedAccount, maskedEmail, normalizeHashPrefix(hashPrefix), e.getClass().getName());
            submitSkippedResetMail(recipientEmail, maskedAccount, maskedEmail, hashPrefix);
            return new ForgotResult(ForgotStatus.OK, 0L, configuredCooldownSeconds);
        }
    }

    public VerifyResult verifyResetToken(String token, String clientIp) {
        if (!StringUtils.hasText(token)) {
            return new VerifyResult(VerifyStatus.OK, false, 0L);
        }
        PasswordResetRateLimiter.RateLimitResult limitResult = rateLimiter.checkVerify(clientIp);
        if (limitResult == null || limitResult.unavailable()) {
            return new VerifyResult(VerifyStatus.SERVICE_UNAVAILABLE, false, 0L);
        }
        if (!limitResult.allowed()) {
            return new VerifyResult(VerifyStatus.RATE_LIMITED, false, limitResult.retryAfterSeconds());
        }
        String digest = PasswordResetTokens.sha256Hex(token);
        String hashPrefix = digest.substring(0, 8);
        try {
            boolean exists = Boolean.TRUE.equals(stringRedisTemplate.hasKey(PASSWORD_RESET_PREFIX + digest));
            return new VerifyResult(VerifyStatus.OK, exists, 0L);
        } catch (Exception e) {
            log.warn("Password reset token verification failed: account=n/a, hashPrefix={}, status=FAILED, exception={}",
                    hashPrefix, e.getClass().getName());
            return new VerifyResult(VerifyStatus.SERVICE_UNAVAILABLE, false, 0L);
        }
    }

    public ResetResult resetPassword(String rawToken, String newPassword) {
        if (!authService.isPasswordStrong(newPassword)) {
            return new ResetResult(ResetStatus.WEAK_PASSWORD);
        }
        if (!StringUtils.hasText(rawToken)) {
            return new ResetResult(ResetStatus.INVALID_TOKEN);
        }
        String digest = PasswordResetTokens.sha256Hex(rawToken);
        String hashPrefix = digest.substring(0, 8);
        String userIdValue;
        try {
            userIdValue = stringRedisTemplate.execute(CONSUME_TOKEN_SCRIPT, List.of(PASSWORD_RESET_PREFIX + digest));
        } catch (Exception e) {
            log.warn("Password reset token consume failed: account=n/a, hashPrefix={}, status=FAILED, exception={}",
                    hashPrefix, e.getClass().getName());
            return new ResetResult(ResetStatus.SERVICE_UNAVAILABLE);
        }
        long userId;
        try {
            if (!StringUtils.hasText(userIdValue)) {
                log.info("Password reset token invalid: account=n/a, hashPrefix={}, status=INVALID_TOKEN", hashPrefix);
                return new ResetResult(ResetStatus.INVALID_TOKEN);
            }
            userId = Long.parseLong(userIdValue.trim());
            if (userId <= 0) {
                log.info("Password reset token invalid: account=n/a, hashPrefix={}, status=INVALID_TOKEN", hashPrefix);
                return new ResetResult(ResetStatus.INVALID_TOKEN);
            }
        } catch (NumberFormatException e) {
            log.info("Password reset token invalid: account=n/a, hashPrefix={}, status=INVALID_TOKEN", hashPrefix);
            return new ResetResult(ResetStatus.INVALID_TOKEN);
        }

        User user;
        try {
            user = authService.getUserById(userId);
        } catch (Exception e) {
            log.warn("Password reset user lookup failed: account=n/a, hashPrefix={}, status=FAILED, exception={}",
                    hashPrefix, e.getClass().getName());
            return new ResetResult(ResetStatus.FAILED);
        }
        if (user == null || !StringUtils.hasText(user.getUsername()) || !StringUtils.hasText(user.getPassword())) {
            log.info("Password reset token invalid: account={}, hashPrefix={}, status=INVALID_TOKEN",
                    user == null ? "n/a" : maskedAccountFor(user, null), hashPrefix);
            return new ResetResult(ResetStatus.INVALID_TOKEN);
        }

        String username = user.getUsername();
        String maskedAccount = PasswordResetTokens.maskUsername(username);
        String userEmailRaw = trimToNull(user.getEmail());
        String maskedEmail = userEmailRaw == null ? "n/a" : PasswordResetTokens.maskEmail(userEmailRaw);
        String oldEncodedPassword = user.getPassword();
        String newEncodedPassword;
        try {
            newEncodedPassword = passwordEncoder.encode(newPassword);
        } catch (Exception e) {
            log.warn("Password reset password encoding failed: account={}, email={}, hashPrefix={}, status=FAILED, "
                            + "exception={}",
                    maskedAccount, maskedEmail, hashPrefix, e.getClass().getName());
            return new ResetResult(ResetStatus.FAILED);
        }
        int updated;
        try {
            updated = userDao.updatePasswordByUserId(user.getUserId(), newEncodedPassword);
        } catch (Exception e) {
            log.warn("Password reset database update failed: account={}, email={}, hashPrefix={}, status=FAILED, "
                            + "exception={}",
                    maskedAccount, maskedEmail, hashPrefix, e.getClass().getName());
            return new ResetResult(ResetStatus.FAILED);
        }
        if (updated <= 0) {
            log.warn("Password reset database update affected no rows: account={}, email={}, hashPrefix={}, status=FAILED",
                    maskedAccount, maskedEmail, hashPrefix);
            return new ResetResult(ResetStatus.FAILED);
        }

        try {
            stringRedisTemplate.delete(PASSWORD_RESET_USER_PREFIX + userId);
        } catch (Exception e) {
            log.warn("Password reset pointer cleanup failed: account={}, hashPrefix={}, exception={}",
                    maskedAccount, hashPrefix, e.getClass().getName());
        }

        if (!invalidateSessionsWithRetry(username)) {
            boolean rollbackSucceeded = rollbackPasswordWithRetry(user.getUserId(), oldEncodedPassword);
            if (rollbackSucceeded) {
                log.error("Password reset session invalidation failed; password rolled back: account={}, email={}, "
                                + "hashPrefix={}, status=FAILED",
                        maskedAccount, maskedEmail, hashPrefix);
            } else {
                log.error("Password reset session invalidation failed and password rollback failed: account={}, "
                                + "email={}, hashPrefix={}, status=FAILED, rollbackFailed=true",
                        maskedAccount, maskedEmail, hashPrefix);
            }
            return new ResetResult(ResetStatus.SESSION_UNAVAILABLE);
        }

        if (isValidEmail(userEmailRaw)) {
            try {
                mailService.sendPasswordChangedNotice(userEmailRaw, maskedAccount);
                log.info("Password changed notice submitted: account={}, email={}, hashPrefix={}, status=SCHEDULED",
                        maskedAccount, maskedEmail, hashPrefix);
            } catch (TaskRejectedException e) {
                log.warn("Password changed notice rejected: account={}, email={}, hashPrefix={}, status=FAILED, "
                                + "exception={}",
                        maskedAccount, maskedEmail, hashPrefix, e.getClass().getName());
            }
        } else {
            log.info("Password changed notice skipped: account={}, email={}, hashPrefix={}, status=SKIPPED",
                    maskedAccount, maskedEmail, hashPrefix);
        }
        log.info("Password reset completed: account={}, email={}, hashPrefix={}, status=SUCCESS",
                maskedAccount, maskedEmail, hashPrefix);
        return new ResetResult(ResetStatus.SUCCESS);
    }

    private User findAccount(String input, boolean emailInput) {
        if (!StringUtils.hasText(input)) {
            return null;
        }
        if (emailInput) {
            User matched = firstUser(userDao.getUserByEmail(input.toLowerCase(Locale.ROOT)));
            if (matched != null) {
                return matched;
            }
            matched = firstUser(userDao.getUserByEmail(input));
            if (matched != null) {
                return matched;
            }
            List<User> candidates = userDao.listUsers(input, null, 50, 0);
            if (candidates != null) {
                for (User candidate : candidates) {
                    if (candidate != null && candidate.getEmail() != null
                            && candidate.getEmail().equalsIgnoreCase(input)) {
                        return candidate;
                    }
                }
            }
            return null;
        }
        return firstUser(userDao.getUserByUsername(input));
    }

    private static User firstUser(List<User> users) {
        if (users == null || users.isEmpty()) {
            return null;
        }
        return users.get(0);
    }

    private boolean isAccountActive(User user) {
        String status = user.getStatus();
        if (status == null || status.isBlank()) {
            return true;
        }
        return STATUS_ACTIVE.equalsIgnoreCase(status.trim());
    }

    private static boolean isValidEmail(String email) {
        return StringUtils.hasText(email) && EMAIL_PATTERN.matcher(email).matches();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String maskedAccountFor(User user, String input) {
        if (user != null) {
            if (StringUtils.hasText(user.getUsername())) {
                return PasswordResetTokens.maskUsername(user.getUsername());
            }
            if (StringUtils.hasText(user.getEmail())) {
                return PasswordResetTokens.maskEmail(user.getEmail());
            }
        }
        return maskInput(input);
    }

    private static String maskInput(String input) {
        if (!StringUtils.hasText(input)) {
            return "***";
        }
        return input.indexOf('@') >= 0
                ? PasswordResetTokens.maskEmail(input)
                : PasswordResetTokens.maskUsername(input);
    }

    private int cooldownSeconds() {
        return Math.max(1, properties.getCooldownSeconds());
    }

    private static String utcDatePart() {
        return LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    private void runDummyReservation() {
        executeDummy("reserve_quota", () -> stringRedisTemplate.execute(RESERVE_SEND_QUOTA_SCRIPT,
                List.of(DUMMY_COOLDOWN_KEY, DUMMY_DAILY_KEY),
                String.valueOf(DUMMY_TTL_SECONDS),
                String.valueOf(Math.max(1, properties.getDailyLimit())),
                String.valueOf(DUMMY_TTL_SECONDS)));
    }

    private void runDummyWriteOps() {
        executeDummy("get_pointer", () -> stringRedisTemplate.opsForValue().get(DUMMY_POINTER_KEY));
        executeDummy("delete_digest", () -> stringRedisTemplate.delete(DUMMY_DIGEST_KEY));
        executeDummy("set_digest", () -> stringRedisTemplate.opsForValue()
                .set(DUMMY_DIGEST_KEY, "0", DUMMY_TTL_SECONDS, TimeUnit.SECONDS));
        executeDummy("set_pointer", () -> stringRedisTemplate.opsForValue()
                .set(DUMMY_POINTER_KEY, "0", DUMMY_TTL_SECONDS, TimeUnit.SECONDS));
    }

    private void executeDummy(String operation, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("Password reset dummy store operation failed: operation={}, exception={}",
                    operation, e.getClass().getName());
        }
    }

    private void logSkip(String maskedAccount, String maskedEmail, String hashPrefix, String reason) {
        log.info("Password reset skipped: account={}, email={}, hashPrefix={}, status=SKIPPED, reason={}",
                safeLogValue(maskedAccount), safeLogValue(maskedEmail),
                normalizeHashPrefix(hashPrefix), reason);
    }

    private void submitResetMail(PasswordResetMailService.PasswordResetMailTask task, String maskedAccount,
                                 String maskedEmail, String hashPrefix) {
        try {
            mailService.sendPasswordReset(task);
            if (task.isShouldSend()) {
                log.info("Password reset mail task submitted: account={}, email={}, hashPrefix={}, status=SCHEDULED",
                        safeLogValue(maskedAccount), safeLogValue(maskedEmail), normalizeHashPrefix(hashPrefix));
            }
        } catch (TaskRejectedException e) {
            log.warn("Password reset mail task rejected: account={}, email={}, hashPrefix={}, status=FAILED, exception={}",
                    safeLogValue(maskedAccount), safeLogValue(maskedEmail),
                    normalizeHashPrefix(hashPrefix), e.getClass().getName());
        }
    }

    private void submitSkippedResetMail(String recipientEmail, String maskedAccount,
                                        String maskedEmail, String hashPrefix) {
        PasswordResetMailService.PasswordResetMailTask task = new PasswordResetMailService.PasswordResetMailTask(
                false, recipientEmail, null, maskedAccount, hashPrefix);
        submitResetMail(task, maskedAccount, maskedEmail, hashPrefix);
    }

    private boolean invalidateSessionsWithRetry(String username) {
        if (markAsLoggedOutOnce(username)) {
            return true;
        }
        return markAsLoggedOutOnce(username);
    }

    private boolean markAsLoggedOutOnce(String username) {
        try {
            int result = authService.markAsLoggedOut(username);
            return result >= 0;
        } catch (Exception e) {
            log.warn("Session invalidation attempt failed: account={}, exception={}",
                    PasswordResetTokens.maskUsername(username), e.getClass().getName());
            return false;
        }
    }

    private boolean rollbackPasswordWithRetry(Long userId, String oldEncodedPassword) {
        if (rollbackPasswordOnce(userId, oldEncodedPassword)) {
            return true;
        }
        return rollbackPasswordOnce(userId, oldEncodedPassword);
    }

    private boolean rollbackPasswordOnce(Long userId, String oldEncodedPassword) {
        try {
            return userDao.updatePasswordByUserId(userId, oldEncodedPassword) > 0;
        } catch (Exception e) {
            log.warn("Password rollback attempt failed: userId={}, exception={}",
                    userId, e.getClass().getName());
            return false;
        }
    }

    private static String safeLogValue(String value) {
        return StringUtils.hasText(value) ? value : "n/a";
    }

    private static String normalizeHashPrefix(String hashPrefix) {
        if (!StringUtils.hasText(hashPrefix)) {
            return "n/a";
        }
        String trimmed = hashPrefix.trim();
        return trimmed.length() > 8 ? trimmed.substring(0, 8) : trimmed;
    }
}
