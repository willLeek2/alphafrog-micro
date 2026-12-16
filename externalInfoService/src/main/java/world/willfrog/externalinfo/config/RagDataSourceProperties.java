package world.willfrog.externalinfo.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 知识库独立数据源配置（{@code alphafrog.datasource.rag}）。
 *
 * <p>host 为空表示不启用独立数据源：知识库组件沿用本服务原有的主库数据源，
 * 不新建任何连接池。host 配置了就必须同时配置 user 与 password，漏配时启动失败，
 * 不静默连到主库。</p>
 */
@Data
@ConfigurationProperties(prefix = "alphafrog.datasource.rag")
public class RagDataSourceProperties {

    /** 知识库数据库主机；为空表示不启用独立数据源。 */
    private String host;

    /** 知识库数据库端口，默认 5432。 */
    private int port = 5432;

    /** 知识库数据库名，默认 alphafrog_rag。 */
    private String database = "alphafrog_rag";

    /** 知识库数据库账号。 */
    private String user;

    /** 知识库数据库口令。 */
    private String password;
}
