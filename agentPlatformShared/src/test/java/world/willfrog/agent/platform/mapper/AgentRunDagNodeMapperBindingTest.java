package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.LocalCacheScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AgentRunDagNodeMapper.xml 的 host-only 结构验证。
 *
 * <p>不依赖 PostgreSQL，只验证接口方法与 XML 语句一一对应、参数绑定名称一致。
 * 旧取消协议的语句随已删除的取消对账器与取消工作器一起下线，不再在这里逐条断言。</p>
 */
class AgentRunDagNodeMapperBindingTest {

    private Configuration configuration;
    private Set<String> xmlStatements;
    private Map<String, Set<String>> methodParams;

    private static Configuration buildConfiguration() throws Exception {
        Configuration cfg = new Configuration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.setLocalCacheScope(LocalCacheScope.STATEMENT);
        cfg.addMapper(AgentRunDagNodeMapper.class);

        String xmlPath = System.getProperty("user.dir")
                + "/../agentPlatformShared/src/main/resources/mapper/AgentRunDagNodeMapper.xml";
        String xml;
        if (Files.exists(Paths.get(xmlPath))) {
            xml = Files.readString(Paths.get(xmlPath));
        } else {
            xmlPath = "mapper/AgentRunDagNodeMapper.xml";
            xml = new String(Resources.getResourceAsStream(xmlPath).readAllBytes());
        }
        new XMLMapperBuilder(new StringReader(xml), cfg, xmlPath,
                cfg.getSqlFragments()).parse();
        return cfg;
    }

    @BeforeEach
    void setUp() throws Exception {
        configuration = buildConfiguration();

        xmlStatements = new HashSet<>();
        for (MappedStatement ms : configuration.getMappedStatements()) {
            xmlStatements.add(ms.getId().substring(ms.getId().lastIndexOf('.') + 1));
        }

        methodParams = new HashMap<>();
        for (Method m : AgentRunDagNodeMapper.class.getDeclaredMethods()) {
            Set<String> params = new HashSet<>();
            for (Parameter p : m.getParameters()) {
                org.apache.ibatis.annotations.Param paramAnno =
                        p.getAnnotation(org.apache.ibatis.annotations.Param.class);
                if (paramAnno != null) {
                    params.add(paramAnno.value());
                }
            }
            methodParams.put(m.getName(), params);
        }
    }

    @Test
    void allInterfaceMethodsHaveXmlStatements() {
        List<String> missing = new ArrayList<>();
        for (String method : methodParams.keySet()) {
            if (!xmlStatements.contains(method)) {
                missing.add(method);
            }
        }
        assertThat(missing).as("接口方法缺少 XML statement").isEmpty();
    }

    @Test
    void noOrphanXmlStatements() {
        List<String> orphans = new ArrayList<>();
        for (String stmt : xmlStatements) {
            if (!methodParams.containsKey(stmt)) {
                orphans.add(stmt);
            }
        }
        assertThat(orphans).as("XML statement 无对应接口方法").isEmpty();
    }

    @Test
    void allXmlBindParamsMatchMethodParamAnnotations() {
        List<String> mismatches = new ArrayList<>();
        for (String id : xmlStatements) {
            String fullId = AgentRunDagNodeMapper.class.getName() + "." + id;
            MappedStatement ms = configuration.getMappedStatement(fullId);

            Set<String> javaParams = methodParams.getOrDefault(id, Set.of());
            Map<String, Object> paramMap = new HashMap<>();
            for (String p : javaParams) {
                paramMap.put(p, buildDummyValue(p));
            }

            BoundSql boundSql = ms.getSqlSource().getBoundSql(paramMap);
            for (ParameterMapping pm : boundSql.getParameterMappings()) {
                String prop = pm.getProperty();
                String root = prop.contains(".") ? prop.substring(0, prop.indexOf('.')) : prop;
                if (!javaParams.contains(root)) {
                    mismatches.add(id + ": XML 参数 '" + root + "' 不在 Java @Param 中 [" + javaParams + "]");
                }
            }
        }
        assertThat(mismatches).as("XML #{} 参数应与 Java @Param 名称一致").isEmpty();
    }

    private Object buildDummyValue(String paramName) {
        return switch (paramName) {
            case "generation", "attempt", "batchSize", "initialBackoffSeconds",
                 "expectedGeneration", "expectedNotfoundRetryCount", "expectedRpcRetryCount",
                 "expectedFrontierVersion", "expectedResumeLeaseVersion",
                 "oldGeneration", "newGeneration", "backoffSeconds", "leaseSeconds" -> 1;
            case "nodeVersion", "expectedNodeVersion", "expectedNodeVersionLong" -> 1L;
            default -> "dummy";
        };
    }
}
