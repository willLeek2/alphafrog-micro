package world.willfrog.alphafrogmicro.frontend.service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jwts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.dao.user.UserInviteCodeDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.pojo.user.UserInviteCode;
import world.willfrog.alphafrogmicro.frontend.config.JwtConfig;
import world.willfrog.alphafrogmicro.frontend.model.AuthErrorCodes;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityManager;
import world.willfrog.alphafrogmicro.frontend.util.PasswordResetTokens;

import javax.crypto.SecretKey;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuthService {

    private final JwtConfig jwtConfig;
    private final SecretKey secretKey;
    private final UserDao userDao;
    private final UserInviteCodeDao userInviteCodeDao;
    private final RedisTemplate<String, Object> redisTemplate;
    private final PasswordEncoder passwordEncoder;
    private final AuthObservabilityManager authObservabilityManager;

    private static final String LOGIN_STATUS_PREFIX = "login_status:";
    private static final String TOKEN_VERSION_PREFIX = "auth:tv:";
    private static final String TOKEN_BLACKLIST_PREFIX = "auth:jti:bl:";
    private static final String SID_BLACKLIST_PREFIX = "auth:sid:bl:";
    private static final String ACTIVE_SIDS_PREFIX = "auth:sids:";
    private static final String STATUS_ACTIVE = "ACTIVE";
    public static final String CLAIM_TOKEN_VERSION = "tv";
    public static final String CLAIM_SESSION_ID = "sid";

    @Value("${auth.session.multi-session-policy:REPLACE}")
    private String multiSessionPolicy = AuthErrorCodes.POLICY_REPLACE;

    @Value("${auth.session.max-sessions:3}")
    private int maxSessions = 3;

    public static final int RESULT_SUCCESS = 1;
    public static final int RESULT_ERROR = -1;
    public static final int RESULT_WEAK_PASSWORD = -2;
    public static final int RESULT_INVALID_INVITE_CODE = -3;
    public static final int RESULT_DUPLICATED_USER = -4;
    public static final int RESULT_INVALID_TOKEN = -5;
    public static final int RESULT_INVALID_OLD_PASSWORD = -6;
    public static final int RESULT_USERNAME_EXISTS = -7;
    public static final int RESULT_EMAIL_EXISTS = -8;
    public static final int RESULT_INVITE_USED = -9;
    public static final int RESULT_INVITE_EXPIRED = -10;
    public static final int RESULT_SESSION_INVALIDATION_FAILED = -11;

    public record IssuedLogin(String token, long expiresInSeconds, String sessionPolicy) {
    }

    public record ParsedAccess(
            String username,
            String jti,
            String sid,
            long tokenVersion,
            Date expiresAt,
            boolean signatureValid,
            boolean expired
    ) {
    }

    public enum LogoutOutcome {
        OK, UNAUTHORIZED, FORBIDDEN, SERVICE_UNAVAILABLE
    }

    public static class SessionStoreUnavailableException extends RuntimeException {
        public SessionStoreUnavailableException(String message) {
            super(message);
        }

        public SessionStoreUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public String generateToken(String username) {
        String sid = UUID.randomUUID().toString();
        if (!rememberActiveSession(username, sid, jwtConfig.getExpiration())) {
            throw new SessionStoreUnavailableException("failed to remember session for " + username);
        }
        return issueToken(username, currentTokenVersion(username), sid);
    }

    public IssuedLogin issueLoginSession(String username) {
        String policy = normalizedPolicy();
        String sid = UUID.randomUUID().toString();
        long ttlMillis = jwtConfig.getExpiration();
        if (!rememberActiveSession(username, sid, ttlMillis)) {
            throw new SessionStoreUnavailableException("failed to remember session for " + username);
        }
        if (AuthErrorCodes.POLICY_REPLACE.equals(policy)) {
            if (!bumpTokenVersion(username)) {
                throw new SessionStoreUnavailableException("failed to bump token version for " + username);
            }
            if (!clearActiveSessions(username)) {
                throw new SessionStoreUnavailableException("failed to clear sessions for " + username);
            }
            if (!rememberActiveSession(username, sid, ttlMillis)) {
                throw new SessionStoreUnavailableException("failed to restore session for " + username);
            }
        }
        String token = issueToken(username, currentTokenVersion(username), sid);
        if (AuthErrorCodes.POLICY_ALLOW_MULTI.equals(policy) && !trimOldestSessions(username)) {
            throw new SessionStoreUnavailableException("failed to trim sessions for " + username);
        }
        long expiresInSeconds = Math.max(1L, ttlMillis / 1000L);
        return new IssuedLogin(token, expiresInSeconds, policy);
    }

    public boolean isAccessTokenAccepted(String token) {
        return isAccessTokenAccepted(parseAccessToken(token, false));
    }

    public boolean isAccessTokenAccepted(Claims claims) {
        if (claims == null) {
            return false;
        }
        return isSessionLive(
                claims.getSubject(),
                claims.getId(),
                readSessionIdClaim(claims),
                readTokenVersionClaim(claims));
    }

    public boolean isAccessTokenAccepted(ParsedAccess parsed) {
        if (parsed == null || !parsed.signatureValid() || parsed.expired()) {
            return false;
        }
        return isSessionLive(parsed.username(), parsed.jti(), parsed.sid(), parsed.tokenVersion());
    }

    private boolean isSessionLive(String username, String jti, String sid, long tokenVersion) {
        if (username == null || username.isBlank()) {
            return false;
        }
        if (jti != null && !jti.isBlank() && isBlacklisted(jti)) {
            return false;
        }
        if (sid != null && !sid.isBlank() && isSidBlacklisted(sid)) {
            return false;
        }
        if (tokenVersion != currentTokenVersion(username)) {
            return false;
        }
        if (AuthErrorCodes.POLICY_ALLOW_MULTI.equals(normalizedPolicy())) {
            if (sid != null && !sid.isBlank() && !isActiveSession(username, sid)) {
                return false;
            }
        }
        return true;
    }

    public ParsedAccess parseAccessToken(String token, boolean allowExpired) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(secretKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            return toParsedAccess(claims, true, false);
        } catch (ExpiredJwtException ex) {
            if (!allowExpired || ex.getClaims() == null) {
                return new ParsedAccess(null, null, null, 0L, null, true, true);
            }
            return toParsedAccess(ex.getClaims(), true, true);
        } catch (RuntimeException ex) {
            return new ParsedAccess(null, null, null, 0L, null, false, false);
        }
    }

    public LogoutOutcome revokeAccessToken(String token, String requestedUsername) {
        ParsedAccess parsed = parseAccessToken(token, true);
        if (parsed == null || !parsed.signatureValid() || parsed.username() == null) {
            return LogoutOutcome.UNAUTHORIZED;
        }
        if (requestedUsername != null && !requestedUsername.isBlank()
                && !requestedUsername.equals(parsed.username())) {
            return LogoutOutcome.FORBIDDEN;
        }
        if (parsed.expired()) {
            return LogoutOutcome.OK;
        }
        boolean revoked;
        if (parsed.jti() == null || parsed.jti().isBlank()) {
            // 升级前签发的令牌没有令牌编号。退出时递增账号版本号，让这类旧令牌全部失效。
            // 多设备策略下，同账号其他设备会一起下线；这种情况只出现在升级后令牌过期之前。
            revoked = invalidateLegacyAccess(parsed.username());
        } else {
            revoked = blacklist(parsed.jti(), parsed.expiresAt());
            if (revoked) {
                forgetSession(parsed.username(), parsed.sid());
                blacklistSid(parsed.sid(), parsed.expiresAt());
            }
        }
        return revoked ? LogoutOutcome.OK : LogoutOutcome.SERVICE_UNAVAILABLE;
    }

    public String normalizedPolicy() {
        if (multiSessionPolicy != null
                && AuthErrorCodes.POLICY_ALLOW_MULTI.equalsIgnoreCase(multiSessionPolicy.trim())) {
            return AuthErrorCodes.POLICY_ALLOW_MULTI;
        }
        return AuthErrorCodes.POLICY_REPLACE;
    }

    // 验证用户的用户名和密码
    public boolean validateCredentials(String username, String password) {
        List<User> matchedUsers = userDao.getUserByUsername(username);
        if (matchedUsers.isEmpty()) {
            return false;
        }

        return passwordEncoder.matches(password, matchedUsers.get(0).getPassword());
    }

    public User getUserByUsername(String username) {
        List<User> matchedUsers = userDao.getUserByUsername(username);
        if (matchedUsers.isEmpty()) {
            return null;
        }
        return matchedUsers.get(0);
    }

    public User getUserByEmail(String email) {
        List<User> matchedUsers = userDao.getUserByEmail(email);
        if (matchedUsers.isEmpty()) {
            return null;
        }
        return matchedUsers.get(0);
    }

    public User getUserById(Long userId) {
        if (userId == null) {
            return null;
        }
        return userDao.getUserById(userId);
    }

    public boolean isUserActive(String username) {
        User user = getUserByUsername(username);
        if (user == null) {
            return true;
        }
        return isUserActive(user);
    }

    public boolean isUserActive(User user) {
        if (user == null) {
            return false;
        }
        String status = user.getStatus();
        if (status == null || status.isBlank()) {
            return false;
        }
        return STATUS_ACTIVE.equalsIgnoreCase(status.trim());
    }

    // 标记、判断每个用户是否登录的工具函数

    public int markAsLoggedIn(String username) {
        String key = LOGIN_STATUS_PREFIX + username;
        boolean setCalled = true;
        boolean setSuccess = false;
        String errorClass = null;
        Boolean keyExistsAfterWrite = null;
        Long ttlAfterWriteMs = null;
        Long configuredTtlMinutes = jwtConfig.getExpirationByMinutes();
        Long actualTtlMs = null;
        try {
            redisTemplate.opsForValue().set(key, true, configuredTtlMinutes, TimeUnit.MINUTES);
            setSuccess = true;
        } catch (Exception e) {
            errorClass = e.getClass().getName();
            log.error("Failed to mark user as logged in", e);
        }
        if (setSuccess) {
            try {
                keyExistsAfterWrite = Boolean.TRUE.equals(redisTemplate.hasKey(key));
                Long ttlSeconds = redisTemplate.getExpire(key, TimeUnit.SECONDS);
                ttlAfterWriteMs = ttlSeconds != null ? ttlSeconds * 1000L : null;
                actualTtlMs = ttlAfterWriteMs;
            } catch (Exception e) {
                if (errorClass == null) {
                    errorClass = e.getClass().getName();
                }
                log.warn("Failed to verify login_status after write: {}", username, e);
            }
        }
        try {
            authObservabilityManager.emitLoginStatusWrite(
                    username, setCalled, setSuccess, null, configuredTtlMinutes,
                    actualTtlMs, keyExistsAfterWrite, ttlAfterWriteMs, errorClass);
        } catch (Exception e) {
            log.warn("Failed to emit login status write observability", e);
        }
        return setSuccess ? 1 : -1;
    }

    public boolean checkIfLoggedIn(String username) {
        String key = LOGIN_STATUS_PREFIX + username;
        boolean exists = false;
        try {
            exists = Boolean.TRUE.equals(redisTemplate.hasKey(key));
        } catch (Exception e) {
            log.warn("Failed to check login_status existence: {}", username, e);
            try {
                authObservabilityManager.emitLoginStatusCheck(username, false, null, e.getClass().getName());
            } catch (Exception emitEx) {
                log.warn("Failed to emit login status check observability", emitEx);
            }
            return false;
        }

        Long ttlMs = null;
        String errorClass = null;
        try {
            Long ttlSeconds = redisTemplate.getExpire(key, TimeUnit.SECONDS);
            ttlMs = ttlSeconds != null && ttlSeconds >= 0 ? ttlSeconds * 1000L : null;
        } catch (Exception e) {
            errorClass = e.getClass().getName();
            log.warn("Failed to probe login_status TTL: {}", username, e);
        }

        try {
            authObservabilityManager.emitLoginStatusCheck(username, exists, ttlMs, errorClass);
        } catch (Exception e) {
            log.warn("Failed to emit login status check observability", e);
        }
        return exists;
    }

    /**
     * 只删除管理员登录写入的在线标记 {@code login_status:{username}}。
     * 管理员登录在签发令牌失败时必须清掉这个标记，否则后续 24 小时都会被「已登录」拦住。
     */
    public void clearOnlineMark(String username) {
        try {
            redisTemplate.delete(LOGIN_STATUS_PREFIX + username);
        } catch (Exception e) {
            log.warn("Failed to clear online mark: {}", username, e);
        }
    }

    public int markAsLoggedOut(String username) {
        if (!invalidateLegacyAccess(username)) {
            return -1;
        }
        String key = LOGIN_STATUS_PREFIX + username;
        try {
            if(Boolean.TRUE.equals(redisTemplate.hasKey(key))){
                redisTemplate.delete(key);
                return 1;
            } else {
                return 0;
            }
        } catch (Exception e) {
            log.error("Failed to mark user as logged out: account={}, exception={}",
                    PasswordResetTokens.maskUsername(username), e.getClass().getName());
            return -1;
        }
    }

    // 注册用户
    @Transactional
    public int register(String username, String password, String email, String inviteCode) {
        // 密码安全检查
        if (!isPasswordStrong(password)) {
            log.warn("Weak password attempt for user: {}", username);
            return RESULT_WEAK_PASSWORD;
        }

        if (inviteCode == null || inviteCode.trim().isEmpty()) {
            return RESULT_INVALID_INVITE_CODE;
        }

        if (getUserByUsername(username) != null) {
            return RESULT_USERNAME_EXISTS;
        }
        if (getUserByEmail(email) != null) {
            return RESULT_EMAIL_EXISTS;
        }

        long currentTimeMillis = System.currentTimeMillis();
        User user = new User();

        // 四个必填字段
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(password)); // 使用BCrypt加密密码
        user.setEmail(email);
        user.setRegisterTime(currentTimeMillis);

        try{
            int insertResult = userDao.insertUser(user);
            if (insertResult <= 0) {
                return RESULT_ERROR;
            }

            User savedUser = getUserByUsername(username);
            if (savedUser == null || savedUser.getUserId() == null) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                return RESULT_ERROR;
            }

            int consumeResult = userInviteCodeDao.consumeInviteCode(inviteCode.trim(), savedUser.getUserId());
            if (consumeResult <= 0) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                return classifyInviteFailure(inviteCode.trim());
            }
            return RESULT_SUCCESS;
        } catch (DataIntegrityViolationException e) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return mapDuplicateConstraint(e);
        } catch (Exception e) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            log.error("Failed to register user: {}", username, e);
            return RESULT_ERROR;
        }
    }

    public String createInviteCode(Long createdBy, Integer expiresInHours) {
        for (int i = 0; i < 5; i++) {
            String inviteCode = generateInviteCode();
            UserInviteCode record = new UserInviteCode();
            record.setInviteCode(inviteCode);
            record.setCreatedBy(createdBy);
            record.setExt("{}");
            if (expiresInHours != null && expiresInHours > 0) {
                record.setExpiresAt(OffsetDateTime.now().plusHours(expiresInHours));
            }
            try {
                int affected = userInviteCodeDao.insert(record);
                if (affected > 0) {
                    return inviteCode;
                }
            } catch (Exception e) {
                log.warn("Insert invite code failed, retrying. code={}", inviteCode, e);
            }
        }
        throw new IllegalStateException("failed to create invite code");
    }

    public int changePassword(String username, String oldPassword, String newPassword) {
        User user = getUserByUsername(username);
        if (user == null || user.getUserId() == null) {
            return RESULT_ERROR;
        }
        String oldEncodedPassword = user.getPassword();
        if (!passwordEncoder.matches(oldPassword, oldEncodedPassword)) {
            return RESULT_INVALID_OLD_PASSWORD;
        }
        if (!isPasswordStrong(newPassword)) {
            return RESULT_WEAK_PASSWORD;
        }
        int updated = userDao.updatePasswordByUserId(user.getUserId(), passwordEncoder.encode(newPassword));
        if (updated <= 0) {
            return RESULT_ERROR;
        }
        if (!markAsLoggedOutWithRetry(username)) {
            boolean rollbackSucceeded = rollbackPasswordWithRetry(user.getUserId(), oldEncodedPassword);
            if (rollbackSucceeded) {
                log.error("Session invalidation failed after password change; password rolled back for account={}, "
                        + "status=FAILED", PasswordResetTokens.maskUsername(username));
            } else {
                log.error("Session invalidation failed after password change and password rollback failed for "
                        + "account={}, status=FAILED, rollbackFailed=true",
                        PasswordResetTokens.maskUsername(username));
            }
            return RESULT_SESSION_INVALIDATION_FAILED;
        }
        return RESULT_SUCCESS;
    }

    private boolean markAsLoggedOutWithRetry(String username) {
        if (markAsLoggedOutOnce(username)) {
            return true;
        }
        return markAsLoggedOutOnce(username);
    }

    private boolean markAsLoggedOutOnce(String username) {
        try {
            int result = markAsLoggedOut(username);
            return result >= 0;
        } catch (Exception e) {
            log.warn("Session invalidation attempt failed for account={}, exception={}",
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
            log.warn("Password rollback attempt failed for userId={}, exception={}",
                    userId, e.getClass().getName());
            return false;
        }
    }

    public int updateProfile(String currentUsername, String newUsername, String newEmail) {
        User currentUser = getUserByUsername(currentUsername);
        if (currentUser == null || currentUser.getUserId() == null) {
            return RESULT_ERROR;
        }

        User userWithSameName = getUserByUsername(newUsername);
        if (userWithSameName != null && !userWithSameName.getUserId().equals(currentUser.getUserId())) {
            return RESULT_DUPLICATED_USER;
        }
        User userWithSameEmail = getUserByEmail(newEmail);
        if (userWithSameEmail != null && !userWithSameEmail.getUserId().equals(currentUser.getUserId())) {
            return RESULT_DUPLICATED_USER;
        }

        int updated = userDao.updateProfileByUserId(currentUser.getUserId(), newUsername, newEmail);
        return updated > 0 ? RESULT_SUCCESS : RESULT_ERROR;
    }

    private String issueToken(String username, long tokenVersion, String sid) {
        String jti = UUID.randomUUID().toString();
        Date now = new Date();
        Date expiration = new Date(now.getTime() + jwtConfig.getExpiration());
        return Jwts.builder()
                .id(jti)
                .subject(username)
                .claim(CLAIM_SESSION_ID, sid)
                .claim(CLAIM_TOKEN_VERSION, tokenVersion)
                .issuedAt(now)
                .expiration(expiration)
                .signWith(secretKey)
                .compact();
    }

    private ParsedAccess toParsedAccess(Claims claims, boolean signatureValid, boolean expired) {
        return new ParsedAccess(
                claims.getSubject(),
                claims.getId(),
                readSessionIdClaim(claims),
                readTokenVersionClaim(claims),
                claims.getExpiration(),
                signatureValid,
                expired
        );
    }

    private long readTokenVersionClaim(Claims claims) {
        Object raw = claims.get(CLAIM_TOKEN_VERSION);
        if (raw == null) {
            return 0L;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(raw.toString());
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private String readSessionIdClaim(Claims claims) {
        Object raw = claims.get(CLAIM_SESSION_ID);
        return raw == null ? null : raw.toString();
    }

    private long currentTokenVersion(String username) {
        try {
            Object raw = redisTemplate.opsForValue().get(TOKEN_VERSION_PREFIX + username);
            if (raw == null) {
                return 0L;
            }
            if (raw instanceof Number number) {
                return number.longValue();
            }
            return Long.parseLong(raw.toString());
        } catch (Exception e) {
            log.warn("Failed to read token version: account={}, exception={}",
                    PasswordResetTokens.maskUsername(username), e.getClass().getName());
            return 0L;
        }
    }

    private boolean bumpTokenVersion(String username) {
        try {
            Long next = redisTemplate.opsForValue().increment(TOKEN_VERSION_PREFIX + username);
            return next != null;
        } catch (Exception e) {
            log.error("Failed to bump token version: account={}, exception={}",
                    PasswordResetTokens.maskUsername(username), e.getClass().getName());
            return false;
        }
    }

    private boolean rememberActiveSession(String username, String sid, long ttlMillis) {
        if (sid == null || sid.isBlank()) {
            return false;
        }
        try {
            String key = ACTIVE_SIDS_PREFIX + username;
            redisTemplate.opsForZSet().add(key, sid, System.currentTimeMillis());
            redisTemplate.expire(key, Math.max(1L, ttlMillis), TimeUnit.MILLISECONDS);
            return true;
        } catch (Exception e) {
            log.warn("Failed to remember session: {}", username, e);
            return false;
        }
    }

    private boolean clearActiveSessions(String username) {
        try {
            redisTemplate.delete(ACTIVE_SIDS_PREFIX + username);
            return true;
        } catch (Exception e) {
            log.warn("Failed to clear sessions: account={}, exception={}",
                    PasswordResetTokens.maskUsername(username), e.getClass().getName());
            return false;
        }
    }

    private boolean invalidateLegacyAccess(String username) {
        boolean bumped = bumpTokenVersion(username);
        boolean cleared = clearActiveSessions(username);
        return bumped && cleared;
    }

    private void forgetSession(String username, String sid) {
        if (username == null || sid == null || sid.isBlank()) {
            return;
        }
        try {
            redisTemplate.opsForZSet().remove(ACTIVE_SIDS_PREFIX + username, sid);
        } catch (Exception e) {
            log.warn("Failed to forget session: {}", username, e);
        }
    }

    private boolean isActiveSession(String username, String sid) {
        try {
            Double score = redisTemplate.opsForZSet().score(ACTIVE_SIDS_PREFIX + username, sid);
            return score != null;
        } catch (Exception e) {
            log.warn("Failed to check session: {}", username, e);
            return false;
        }
    }

    private boolean trimOldestSessions(String username) {
        int limit = Math.max(1, maxSessions);
        try {
            String key = ACTIVE_SIDS_PREFIX + username;
            Long size = redisTemplate.opsForZSet().zCard(key);
            if (size == null || size <= limit) {
                return true;
            }
            long extra = size - limit;
            Set<ZSetOperations.TypedTuple<Object>> oldest =
                    redisTemplate.opsForZSet().rangeWithScores(key, 0, extra - 1);
            if (oldest != null) {
                long ttlMs = Math.max(1L, jwtConfig.getExpiration());
                for (ZSetOperations.TypedTuple<Object> tuple : oldest) {
                    Object value = tuple == null ? null : tuple.getValue();
                    if (value == null) {
                        continue;
                    }
                    if (!blacklistSid(value.toString(), new Date(System.currentTimeMillis() + ttlMs))) {
                        return false;
                    }
                }
            }
            redisTemplate.opsForZSet().removeRange(key, 0, extra - 1);
            return true;
        } catch (Exception e) {
            log.warn("Failed to trim sessions: {}", username, e);
            return false;
        }
    }

    private boolean isBlacklisted(String jti) {
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(TOKEN_BLACKLIST_PREFIX + jti));
        } catch (Exception e) {
            log.warn("Failed to read token blacklist: {}", jti, e);
            return false;
        }
    }

    private boolean blacklist(String jti, Date expiresAt) {
        if (jti == null || jti.isBlank()) {
            return false;
        }
        long ttlMs = expiresAt == null ? jwtConfig.getExpiration() : Math.max(1L, expiresAt.getTime() - System.currentTimeMillis());
        try {
            redisTemplate.opsForValue().set(TOKEN_BLACKLIST_PREFIX + jti, true, ttlMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (Exception e) {
            log.warn("Failed to blacklist token: {}", jti, e);
            return false;
        }
    }

    private boolean isSidBlacklisted(String sid) {
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(SID_BLACKLIST_PREFIX + sid));
        } catch (Exception e) {
            log.warn("Failed to read session blacklist: {}", sid, e);
            return false;
        }
    }

    private boolean blacklistSid(String sid, Date expiresAt) {
        if (sid == null || sid.isBlank()) {
            return true;
        }
        long ttlMs = expiresAt == null ? jwtConfig.getExpiration() : Math.max(1L, expiresAt.getTime() - System.currentTimeMillis());
        try {
            redisTemplate.opsForValue().set(SID_BLACKLIST_PREFIX + sid, true, ttlMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (Exception e) {
            log.warn("Failed to blacklist session: {}", sid, e);
            return false;
        }
    }

    private int classifyInviteFailure(String inviteCode) {
        UserInviteCode record = userInviteCodeDao.getByInviteCode(inviteCode);
        if (record == null) {
            return RESULT_INVALID_INVITE_CODE;
        }
        if (record.getUsedBy() != null || "USED".equalsIgnoreCase(blankToEmpty(record.getStatus()))) {
            return RESULT_INVITE_USED;
        }
        if (record.getExpiresAt() != null && record.getExpiresAt().isBefore(OffsetDateTime.now())) {
            return RESULT_INVITE_EXPIRED;
        }
        return RESULT_INVALID_INVITE_CODE;
    }

    private int mapDuplicateConstraint(DataIntegrityViolationException exception) {
        String text = exception.getMostSpecificCause() == null
                ? String.valueOf(exception.getMessage())
                : String.valueOf(exception.getMostSpecificCause().getMessage());
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (lower.contains("alphafrog_user_email_key") || lower.contains("key (email)=")) {
            return RESULT_EMAIL_EXISTS;
        }
        if (lower.contains("alphafrog_user_username_key") || lower.contains("key (username)=")) {
            return RESULT_USERNAME_EXISTS;
        }
        return RESULT_DUPLICATED_USER;
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private String generateInviteCode() {
        return "AF-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
    }

    public boolean isPasswordStrong(String password) {
        if (password == null || password.length() < 8) {
            return false;
        }
        // 检查是否包含至少一个大写字母、一个小写字母和一个数字
        boolean hasUpper = false, hasLower = false, hasDigit = false;
        for (char c : password.toCharArray()) {
            if (Character.isUpperCase(c)) hasUpper = true;
            else if (Character.isLowerCase(c)) hasLower = true;
            else if (Character.isDigit(c)) hasDigit = true;
        }
        return hasUpper && hasLower && hasDigit;
    }

}
