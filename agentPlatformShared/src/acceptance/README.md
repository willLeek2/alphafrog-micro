# Beta 验收代码边界（agentPlatformShared）

本目录只放阶段三验收能力的代码，不属于默认构建，也不会进入默认的 Maven source roots。

- 目录：`java` 放验收用的主源码：`childrun` 包里的 `ChildRunAcceptanceControls`（子运行控制记录的解析与按成员取控制编号），以及 `mapper` 包里的放行点映射接口 `AcceptanceReleasePointMapper`；`resources` 放它的映射文件 `mapper/AcceptanceReleasePointMapper.xml`；`test-java` 放验收用的测试源码：7 张测试控制表的真库用例 `AcceptanceTablesPostgresTest`，整类迁出的 `ChildRunAcceptanceControlsTest`、`AcceptanceReleasePointMapperBindingTest`，以及从默认测试里按用例拆出来的 `AgentRunEventServiceChildRunBindingAcceptanceTest`。
- 只有显式启用 `beta-acceptance` Maven profile 时才编译本目录：`java` 与 `resources` 进主源码和主资源，`test-java` 进测试源码。
- 默认构建不编译本目录，生产 JAR 里不出现验收类；泳道需要验收时由 `af-beta lane start --build-profile beta-acceptance` 点名开启。
- 本目录的代码不得被生产 Spring 扫描、Dubbo 暴露，也不得从默认源码目录反向引用。默认源码只认 `ChildRunControlBinding` 接口与 `ChildRunMemberIdentity`、`ChildRunBinding` 两个中立记录，默认接到 `ChildRunControlBinding.NONE`；验收侧的绑定实现放在 `agentLangchainService` 的 `src/acceptance/java` 里，转到这里的解析规则上。
- 映射文件只搬了位置：映射位置仍是 `classpath*:mapper/*.xml`，接口的包扫描仍覆盖 `world.willfrog.agent.platform.mapper`，所以接口与 XML 都不用改引用。
- 默认测试里的 `AgentRunEventServiceTest` 与这里的 `AgentRunEventServiceChildRunBindingAcceptanceTest` 共用同包的 `AgentRunEventServiceTestSupport` 抽象类（放在默认测试源码里）：替身与准备代码只有一份，验收测试只多一步把真正的解析规则装进被测服务。用例正文是迁出前的原文。

`AcceptanceTablesPostgresTest` 运行在迁移 032 之前的数据库结构上（7 张测试控制表还在），并演练 032 删除、下行重建空表脚本与二次删除。连接串环境变量与默认源码里的 `Stage3WaitContractPostgresTest` 相同；本机不起容器，要在负责人授权的外部 PostgreSQL 上执行。

默认测试源码里的 `DataAnalysisObservabilityContractFixtures` 只给测试使用，本模块按 `maven-jar-plugin` 的 `test-jar` 执行（绑定到 `test-compile` 阶段）把测试源码打成测试源码构件（test-jar），供 `agentLangchainService` 的测试引用。

默认测试里的 `SourceTreeHonestyContractTest` 核对上面几条：默认主源码与主资源里没有 `AcceptanceReleasePointMapper` 的接口与 XML、没有 `ChildRunAcceptanceControls`，也没有任何文件提到它们；两个验收测试类只住在 `src/acceptance/test-java`。

本地验证（Java 17）：

```bash
mvn -pl agentPlatformShared -Pbeta-acceptance test
```

跨到 `agentLangchainService` 时带上 `-am`，并在构建默认生产包之前清理本地 Maven 缓存里带开关的构件。
