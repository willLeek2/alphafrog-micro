# Beta 验收代码边界（agentLangchainService）

本目录只放阶段三验收能力的代码，不属于默认构建，也不会进入默认的 Maven source roots。

- 目录：`java` 放验收用的主源码，即整包迁出的 `world.willfrog.agentlangchain.acceptance` 包（受理入口、放行策略会话、阶段模型、规则命中等验收实现），以及 `tooljob` 包里的 `DurableToolJobFaultInjector`；`test-java` 放验收用的测试源码：`acceptance` 包的 13 个测试类，整类迁出的 `LangchainRunStageModelResolverAcceptanceTest`、`DurableToolJobFaultInjectorTest`，以及从默认测试里按用例拆出来的 `DualPoolWaitGroupNodeExecutorAcceptanceTest`、`WaitMemberResultReceiverAcceptanceTest`。
- 只有显式启用 `beta-acceptance` Maven profile 时才编译本目录：`java` 进主源码，`test-java` 进测试源码。
- 默认构建不编译本目录，生产 JAR 里不出现验收类；泳道需要验收时由 `af-beta lane start --build-profile beta-acceptance` 点名开启。
- 本目录的代码不得被生产 Spring 扫描、Dubbo 暴露，也不得从默认源码目录反向引用。默认源码只认 `extension` 包里的三个中立接口（`RunAdmissionExtension`、`StageModelExtension`、`ReleasePolicyExtension`），生产字段默认接到各自的空实现上，验收实现由本目录的类实现这些接口。
- 默认测试里的 `DualPoolWaitGroupNodeExecutorTest`、`WaitMemberResultReceiverTest` 与这里的两个同名验收测试各共用一个同包的 `…TestSupport` 抽象类（放在默认测试源码里）：替身与准备代码只有一份，验收测试只多一步把验收实现装进被测对象。用例正文是迁出前的原文。

本目录的主源码引用 `agentPlatformShared` 的 `src/acceptance/java` 里的 `ChildRunAcceptanceControls` 与 `AcceptanceReleasePointMapper`，所以打开 profile 构建本模块时必须带上 `-am`，让 `agentPlatformShared` 在同一轮里也按 profile 构建；单独 `-pl agentLangchainService` 会从本地仓库取到不带验收类的构件而编译失败。

默认测试引用了 `agentPlatformShared` 测试源码里的 `DataAnalysisObservabilityContractFixtures`，这个类靠该模块的测试源码构件（test-jar）传递：同一轮构建加上 `-am` 时从本轮产物取；单独构建本模块之前先执行 `mvn -pl agentPlatformShared install`。

默认测试里的 `SourceTreeHonestyContractTest` 核对上面几条：默认主源码与主资源里没有 `acceptance` 包、没有 `DurableToolJobFaultInjector`，也没有任何文件引用这个包。

本地验证（Java 17）：

```bash
mvn -pl agentLangchainService -am -Pbeta-acceptance test-compile
```

并在构建默认生产包之前清理本地 Maven 缓存里带开关的构件。
