package world.willfrog.alphafrogmicro.domestic.fetch.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code alphafrog.datasource.rag} 知识库独立数据源配置。
 *
 * <p>host 为空白表示没有独立知识库库，此时知识库 DAO 直接沿用主库，不创建额外连接池；
 * host 配置了就必须同时给出 user 和 password，缺失会在创建连接池时启动失败，
 * 避免带着空凭据静默连库。</p>
 */
@ConfigurationProperties(prefix = "alphafrog.datasource.rag")
public class RagDataSourceProperties {

    /** 知识库库主机地址，空白表示未启用独立数据源。 */
    private String host = "";

    /** 知识库 PostgreSQL 端口，默认 5432。 */
    private int port = 5432;

    /** 知识库库名，默认 alphafrog_rag。 */
    private String database = "alphafrog_rag";

    /** 知识库库账号，启用独立数据源时必填。 */
    private String user = "";

    /** 知识库库密码，启用独立数据源时必填。 */
    private String password = "";

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getDatabase() {
        return database;
    }

    public void setDatabase(String database) {
        this.database = database;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    /**
     * 启用独立数据源（host 非空白）时校验必填项：user 或 password 为空白直接失败，
     * 缺哪几个配置键就在异常消息里列哪几个。host 本身不在这里校验，
     * 由配置类上的开关条件控制：host 为空时根本不会走到建池这一步。
     */
    public void validateRequired() {
        List<String> missingKeys = new ArrayList<>();
        if (isBlank(user)) {
            missingKeys.add("alphafrog.datasource.rag.user");
        }
        if (isBlank(password)) {
            missingKeys.add("alphafrog.datasource.rag.password");
        }
        if (!missingKeys.isEmpty()) {
            throw new IllegalStateException(
                    "启用知识库独立数据源后缺少必需配置: " + String.join(", ", missingKeys));
        }
    }

    /**
     * 拼装知识库库的 JDBC 连接串。
     */
    public String jdbcUrl() {
        return "jdbc:postgresql://" + host + ":" + port + "/" + database;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
