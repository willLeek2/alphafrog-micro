# Beta 验收代码边界（agentPlatformShared）

本目录只放阶段三验收能力的代码，不属于默认构建，也不会进入默认的 Maven source roots。

- 目录：`java` 放验收用的主源码（例如放行点映射接口），`resources` 放它的映射文件，`test-java` 放验收用的测试源码：7 张测试控制表的真库用例 `AcceptanceTablesPostgresTest`，以及整类迁出的 `ChildRunAcceptanceControlsTest`、`AcceptanceReleasePointMapperBindingTest`。
- 只有显式启用 `beta-acceptance` Maven profile 时才编译本目录：`java` 与 `resources` 进主源码和主资源，`test-java` 进测试源码。
- 默认构建不编译本目录，生产 JAR 里不出现验收类；泳道需要验收时由 `af-beta lane start --build-profile beta-acceptance` 点名开启。
- 本目录的代码不得被生产 Spring 扫描、Dubbo 暴露，也不得从默认源码目录反向引用。

`AcceptanceTablesPostgresTest` 运行在迁移 032 之前的数据库结构上（7 张测试控制表还在），并演练 032 删除、下行重建空表脚本与二次删除。连接串环境变量与默认源码里的 `Stage3WaitContractPostgresTest` 相同；本机不起容器，要在负责人授权的外部 PostgreSQL 上执行。

默认测试源码里的 `DataAnalysisObservabilityContractFixtures` 只给测试使用，本模块按 `maven-jar-plugin` 的 `test-jar` 执行（绑定到 `test-compile` 阶段）把测试源码打成测试源码构件（test-jar），供 `agentLangchainService` 的测试引用。

本地验证（Java 17）：

```bash
mvn -pl agentPlatformShared -Pbeta-acceptance test
```

跨到 `agentLangchainService` 时带上 `-am`，并在构建默认生产包之前清理本地 Maven 缓存里带开关的构件。
