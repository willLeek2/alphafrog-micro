package world.willfrog.alphafrogmicro.frontend.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;
import world.willfrog.alphafrogmicro.frontend.util.PasswordResetTokens;

import java.time.Instant;
import java.util.regex.Pattern;

/**
 * 找回密码相关邮件异步发送服务。
 * <p>
 * 通过 {@link ObjectProvider} 按需获取 {@link JavaMailSender}。Spring Boot 3.2.3 在
 * {@code spring.mail.host} 属性存在但为空字符串时仍可能创建 host 为空的
 * {@link JavaMailSenderImpl}，因此这里同时拒绝取不到组件与 host 为空的情况，只记录告警并跳过，
 * 不影响网关启动与接口响应。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PasswordResetMailService {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final long RETRY_DELAY_MS = 500L;

    private final PasswordResetProperties properties;
    private final ObjectProvider<JavaMailSender> mailSenderProvider;

    /**
     * 找回密码发信任务。手动实现，{@code toString()} 不包含明文令牌与收件邮箱。
     */
    public static final class PasswordResetMailTask {
        private final boolean shouldSend;
        private final String toEmail;
        private final String rawToken;
        private final String maskedAccount;
        private final String hashPrefix;

        public PasswordResetMailTask(boolean shouldSend, String toEmail, String rawToken,
                                     String maskedAccount, String hashPrefix) {
            this.shouldSend = shouldSend;
            this.toEmail = toEmail;
            this.rawToken = rawToken;
            this.maskedAccount = maskedAccount;
            this.hashPrefix = hashPrefix;
        }

        public boolean isShouldSend() {
            return shouldSend;
        }

        public String getToEmail() {
            return toEmail;
        }

        public String getRawToken() {
            return rawToken;
        }

        public String getMaskedAccount() {
            return maskedAccount;
        }

        public String getHashPrefix() {
            return hashPrefix;
        }

        @Override
        public String toString() {
            return "PasswordResetMailTask{"
                    + "shouldSend=" + shouldSend
                    + ", maskedAccount='" + maskedAccount + '\''
                    + ", hashPrefix='" + hashPrefix + '\''
                    + '}';
        }
    }

    @Async("passwordResetMailExecutor")
    public void sendPasswordReset(PasswordResetMailTask task) {
        if (task == null) {
            log.warn("Password reset mail skipped: account=n/a, email=n/a, hashPrefix=n/a, status=SKIPPED");
            return;
        }
        String maskedAccount = safeAccount(task.getMaskedAccount());
        String maskedEmail = safeMaskedEmail(task.getToEmail());
        String hashPrefix = normalizeHashPrefix(task.getHashPrefix());
        if (!task.isShouldSend()) {
            log.info("Password reset mail skipped: account={}, email={}, hashPrefix={}, status=SKIPPED",
                    maskedAccount, maskedEmail, hashPrefix);
            return;
        }
        if (!StringUtils.hasText(properties.getResetBaseUrl())) {
            log.warn("Password reset mail skipped because reset base url is not configured: "
                            + "account={}, email={}, hashPrefix={}, status=SKIPPED",
                    maskedAccount, maskedEmail, hashPrefix);
            return;
        }
        String recipient = task.getToEmail() == null ? null : task.getToEmail().trim();
        if (!StringUtils.hasText(recipient) || !StringUtils.hasText(task.getRawToken())) {
            log.warn("Password reset mail skipped because recipient or token is missing: "
                            + "account={}, email={}, hashPrefix={}, status=SKIPPED",
                    maskedAccount, maskedEmail, hashPrefix);
            return;
        }
        JavaMailSender mailSender = availableMailSender();
        if (mailSender == null) {
            log.warn("Password reset mail skipped because mail sender is unavailable: "
                            + "account={}, email={}, hashPrefix={}, status=SKIPPED",
                    maskedAccount, maskedEmail, hashPrefix);
            return;
        }
        String baseUrl = properties.getResetBaseUrl().trim();
        String separator = baseUrl.contains("?") ? "&" : "?";
        String resetLink = baseUrl + separator + "token=" + task.getRawToken();

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(properties.getMailFrom());
        message.setTo(recipient);
        message.setSubject("AlphaFrog 密码重置");
        long tokenTtlMinutes = Math.max(1, properties.getTokenTtlMinutes());
        message.setText("您好，\n\n"
                + "我们收到了重置 AlphaFrog 账号密码的请求。请在 " + tokenTtlMinutes
                + " 分钟内打开以下链接重置密码：\n\n"
                + resetLink + "\n\n"
                + "该链接仅可使用一次。如非本人操作请忽略本邮件。\n");
        sendWithRetry(mailSender, message, "Password reset mail", maskedAccount, maskedEmail, hashPrefix);
    }

    @Async("passwordResetMailExecutor")
    public void sendPasswordChangedNotice(String toEmail, String maskedAccount) {
        String maskedEmail = safeMaskedEmail(toEmail);
        String account = safeAccount(maskedAccount);
        String recipient = toEmail == null ? null : toEmail.trim();
        if (!StringUtils.hasText(recipient) || !EMAIL_PATTERN.matcher(recipient).matches()) {
            log.warn("Password changed notice skipped because recipient email is invalid: "
                            + "account={}, email={}, hashPrefix=n/a, status=SKIPPED",
                    account, maskedEmail);
            return;
        }
        JavaMailSender mailSender = availableMailSender();
        if (mailSender == null) {
            log.warn("Password changed notice skipped because mail sender is unavailable: "
                            + "account={}, email={}, hashPrefix=n/a, status=SKIPPED",
                    account, maskedEmail);
            return;
        }
        String changedAt = Instant.now().toString();
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(properties.getMailFrom());
        message.setTo(recipient);
        message.setSubject("AlphaFrog 密码已修改");
        message.setText("您好，\n\n"
                + "您的 AlphaFrog 账号密码已于 " + changedAt + "（UTC）修改成功。\n"
                + "如非本人操作请立即联系管理员。\n");
        sendWithRetry(mailSender, message, "Password changed notice", account, maskedEmail, "n/a");
    }

    private void sendWithRetry(JavaMailSender mailSender, SimpleMailMessage message, String kind,
                               String maskedAccount, String maskedEmail, String hashPrefix) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                mailSender.send(message);
                log.info("{} delivered: account={}, email={}, hashPrefix={}, status=DELIVERED",
                        kind, maskedAccount, maskedEmail, hashPrefix);
                return;
            } catch (Exception e) {
                if (attempt == 1) {
                    try {
                        Thread.sleep(RETRY_DELAY_MS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        log.warn("{} failed: account={}, email={}, hashPrefix={}, status=FAILED, exception={}",
                                kind, maskedAccount, maskedEmail, hashPrefix,
                                interrupted.getClass().getName());
                        return;
                    }
                } else {
                    log.warn("{} failed: account={}, email={}, hashPrefix={}, status=FAILED, exception={}",
                            kind, maskedAccount, maskedEmail, hashPrefix, e.getClass().getName());
                    return;
                }
            }
        }
    }

    private JavaMailSender availableMailSender() {
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        if (mailSender == null) {
            return null;
        }
        if (mailSender.getClass() == JavaMailSenderImpl.class
                && !StringUtils.hasText(((JavaMailSenderImpl) mailSender).getHost())) {
            return null;
        }
        return mailSender;
    }

    private static String safeAccount(String maskedAccount) {
        return StringUtils.hasText(maskedAccount) ? maskedAccount : "n/a";
    }

    private static String safeMaskedEmail(String toEmail) {
        return StringUtils.hasText(toEmail) ? PasswordResetTokens.maskEmail(toEmail) : "n/a";
    }

    private static String normalizeHashPrefix(String hashPrefix) {
        if (!StringUtils.hasText(hashPrefix)) {
            return "n/a";
        }
        String trimmed = hashPrefix.trim();
        return trimmed.length() > 8 ? trimmed.substring(0, 8) : trimmed;
    }
}
