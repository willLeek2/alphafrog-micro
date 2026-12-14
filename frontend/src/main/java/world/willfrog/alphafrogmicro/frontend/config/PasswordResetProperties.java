package world.willfrog.alphafrogmicro.frontend.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 找回密码相关配置，默认关闭对外发信。
 */
@Component
@ConfigurationProperties(prefix = "alphafrog.auth.password-reset")
@Data
public class PasswordResetProperties {

    private boolean enabled = false;
    private String resetBaseUrl = "";
    private String mailFrom = "no-reply@alphafrog.local";
    private int tokenTtlMinutes = 30;
    private int cooldownSeconds = 60;
    private int dailyLimit = 5;
    private int ipWindowMinutes = 10;
    private int forgotIpLimit = 10;
    private int verifyIpLimit = 60;
    private String trustedProxies = "";
    private String trustedProxyHeader = "X-Forwarded-For";
}
