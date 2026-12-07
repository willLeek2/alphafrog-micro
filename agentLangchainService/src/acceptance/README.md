# Beta 验收代码边界（agentLangchainService）

本目录只放阶段三验收能力的代码，不属于默认构建，也不会进入默认的 Maven source roots。

- 目录：`java` 放验收用的主源码；`test-java` 放验收用的测试源码，目前有 `acceptance` 包的 13 个测试类，以及整类迁出的 `LangchainRunStageModelResolverAcceptanceTest`、`DurableToolJobFaultInjectorTest`。
- 只有显式启用 `beta-acceptance` Maven profile 时才编译本目录：`java` 进主源码，`test-java` 进测试源码。
- 默认构建不编译本目录，生产 JAR 里不出现验收类；泳道需要验收时由 `af-beta lane start --build-profile beta-acceptance` 点名开启。
- 本目录的代码不得被生产 Spring 扫描、Dubbo 暴露，也不得从默认源码目录反向引用。

默认测试引用了 `agentPlatformShared` 测试源码里的 `DataAnalysisObservabilityContractFixtures`，这个类靠该模块的测试源码构件（test-jar）传递：同一轮构建加上 `-am` 时从本轮产物取；单独构建本模块之前先执行 `mvn -pl agentPlatformShared install`。

本地验证（Java 17）：

```bash
mvn -pl agentLangchainService -am -Pbeta-acceptance test-compile
```

并在构建默认生产包之前清理本地 Maven 缓存里带开关的构件。
