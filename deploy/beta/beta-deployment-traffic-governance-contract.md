# Beta 部署与流量治理合同

## 1. 目标与边界

Beta 控制器负责把部署单变成服务实例。候选容器健康后，控制器停止旧实例；部署单含 `registration` 的提供者还要先通过只读注册可见性检查。控制器只处理容器、端口、健康检查、只读注册可见性检查和应用与容器两层停止期限，不读取 Agent Run、Todo、事务或业务恢复状态，也不代替服务持有 Nacos 注册心跳。

流量选择不再由控制器状态文件或自研精确实例路由器承担。请求实际落到哪里，以 Dubbo 标签路由、同区优先和 Nacos 当前注册为准。`controller-state.json` 只保存部署编排检查点，帮助控制器重启后继续创建、切换、排空或清理。

## 2. 运行时文件

每个部署目录保存一份通过 `manifest.schema.json` 校验的部署单。控制器状态根目录保存一份通过 `controller-state.schema.json` 校验的 `controller-state.json`。

仓库中的 `main-beta-manifest.example.json` 展示主 Beta 环境十个可部署服务的完整结构和当前接口注册形态，其中 off-exchange-asset-service 是需求 09 合并后的常驻合并服务，external-info-service 按需在部署单里出现。它包含明确的演示值，不能原样提交；实际使用前必须替换 Git 提交、构建版本、本机 Image ID 和时间，并按替换后的服务内容重新计算 `serviceSpecSha256`。需要把服务环境文件绑定进部署单时，再把 `runtimeConfigSha256` 从 `null` 改为该文件的 SHA-256；保留 `null` 表示控制器不校验这个摘要。

部署单由调用方提交并在接受后保持不可变。全局状态只有控制器可以写，读取者不得把它当作路由表。写入使用同目录临时文件、文件落盘、原子替换和目录落盘；读取到损坏或无法解释的状态时停止自动操作并报告错误。

两份 Schema 只检查单份 JSON 的结构。跨文件相等关系、部署代际摘要、服务摘要、停止期限关系和实例角色由控制器的合同校验器检查。Nacos 是服务自行注册形成的外部事实，不复制进控制器状态文件。

## 3. 部署单

部署单至少固定：

- `deploymentId`：测试部署标识，不能使用稳定环境保留值 `stable`。
- `trafficScopeId`：`main-beta` 或一个泳道名称；不能使用稳定环境保留值 `stable`。
- `manifestVersion`、完整 Git 提交和部署所有者。
- 每个服务的镜像引用（本地 `name:tag` 或 `repository@sha256:...` 摘要）、本机 Image ID、机器、双宿主端口、健康检查、应用处理期限和容器停止期限。导出 Dubbo 提供者的服务还要保存 Dubbo 应用名和 Nacos 注册键；frontend 等入口或纯消费服务省略 `registration` 字段。

控制器配置 `applicationDrainSeconds` 是这一台控制器管理的所有主 Beta 与泳道服务共同使用的应用处理期限，默认 60 秒且不得小于 6 秒。每份部署单中全部服务的 `applicationDrainSeconds` 都必须等于这个配置值，`drainGraceSeconds` 是 Docker 在发送 `SIGKILL` 前允许容器退出的期限，不能短于对应服务的应用处理期限。Agent 还必须在容器期限中额外保留 5 秒，用于失败记录持久化和进程退出。因此默认配置下，Agent 的应用处理期限是 60 秒，容器期限至少是 65 秒；其它服务的容器期限至少是 60 秒。这样应用有时间完成自己的关闭动作，不会与 Docker 的强制停止边界卡在同一时刻。

Agent 的应用名固定为 `agent-langchain-service`。控制器为这个应用生成一条可推导的关闭时间线：应用处理期限 `T` 写入 Agent 关闭配置，Docker `stop_grace_period` 至少为 `T+5`；Agent 在 `T` 内自然完成已经受理的工作并为剩余 Run 写入失败记录，额外 5 秒供 Dubbo 注销和进程退出使用。Dubbo 静态等待上限为 5 秒，Spring 后续生命周期等待为 0，Run 执行器销毁等待也为 0。应用代码不修改 Spring 或 Dubbo 的生命周期对象。其它服务继续按自己的 `shutdownProfile` 使用 Spring 或 Dubbo 有序关闭，Docker 的容器期限也不能短于其应用处理期限。

服务使用两个固定宿主端口槽。活动实例占一个槽，更新候选占另一个槽；切换完成并清理旧实例后，两者角色互换。容器内端口保持服务自己的固定值，部署单显式保存两组宿主端口。frontend 是唯一的例外：它是人直接访问的 HTTP 入口，不注册 Dubbo 提供者，消费方不会经 Nacos 自动找到新端口，入口地址必须固定，因此 frontend 实例永远使用第一只宿主端口（主 Beta 固定 18090，泳道用该泳道部署单的第一只端口），更新时不做两口翻换。

每台 Beta 机器的全部实例挂同一个固定 docker 网络（机器配置里的网络名、子网和网关，控制器首次创建后幂等复用），不随滚动新建或回收网络。子网必须留在 `172.16.0.0/12` 内并避开 docker 默认自动池，容器源地址才能留在宿主 PostgreSQL `pg_hba` 的放行段里。服务间通信不经过 docker 网络：Dubbo 注册宿主可路由地址与发布端口，依赖也经宿主地址访问。

## 4. 注册拓扑与官方路由

本合同按仓库固定的 Dubbo 3.3.2 行为编写。标签筛选以官方 [`TagStateRouter`](https://github.com/apache/dubbo/blob/dubbo-3.3.2/dubbo-cluster/src/main/java/org/apache/dubbo/rpc/cluster/router/tag/TagStateRouter.java) 为准；跨注册订阅的同区优先以官方 [`ZoneAwareClusterInvoker`](https://github.com/apache/dubbo/blob/dubbo-3.3.2/dubbo-cluster/src/main/java/org/apache/dubbo/rpc/cluster/support/registry/ZoneAwareClusterInvoker.java) 为准。升级 Dubbo 时必须先重跑真实路由顺序测试，再确认下面的回落关系仍成立。

Beta 和生产共享同一台 Nacos 服务，但使用两套逻辑注册配置：

| 逻辑注册 | Nacos 分组 | Dubbo zone | 订阅方 |
|----------|------------|------------|--------|
| Beta | `alphafrog-beta` | `beta` | Beta 消费方 |
| 生产 | `DEFAULT_GROUP` | `prod` | Beta 与生产消费方按各自配置 |

Beta 消费方同时订阅两路。多注册中心场景下 Dubbo 的外层合并集群默认就是原生 `zone-aware`，控制器不写全局 `dubbo.consumer.cluster`：该键一旦写到全局 consumer，单注册中心内部也会套用 zone-aware，内层把直连提供者强转成 `ClusterInvoker` 直接抛 `ClassCastException`（Dubbo 3.3.2 `ZoneAwareClusterInvoker` 首行强转）。生产服务的现有 Dubbo 配置没有另设 Nacos 分组，因此 Beta 消费方的生产路订阅 Nacos 默认分组 `DEFAULT_GROUP`。Beta registry 标记为官方 `preferred=true`，因此当前 Beta 消费方先选 Beta 路；Beta 路对该服务没有可用提供者时才落到生产路。生产服务只订阅它现有的默认分组，不反向看到 Beta 实例。

导出 Dubbo 提供者的 Beta 服务进程使用控制器注入的 Dubbo 配置自行注册并维持心跳。frontend 这类入口或纯消费服务仍订阅两路，但不注册提供者。Beta 逻辑注册内部使用 Dubbo 原生标签路由：

- 主 Beta 实例不带静态泳道标签。
- 泳道实例通过 `dubbo.provider.parameters["dubbo.tag"]` 写入官方提供者标签；主 Beta 不写该参数。
- 请求通过官方附件 `dubbo.tag` 携带泳道标签。
- 有同标实例时只选同标实例；没有同标实例时按 Dubbo 默认的非强制标签语义回落到无标主 Beta。

Dubbo 先选择 registry，再在该 registry 内执行标签路由，不会因为所选 Beta registry 中缺少某个标签而返回外层重选生产 registry。因此，三级回落依赖一个运行约束：只要某服务还有任何泳道实例，Beta registry 中必须同时保留该服务的无标签主 Beta 实例。控制器在接受泳道部署前检查状态中对应主 Beta 服务已经有活动实例；泳道实例仍存在时拒绝删除对应主 Beta 服务。这项检查只能阻止状态中明显非法的拓扑，不能证明 Nacos 现场仍有可用的主 Beta。整个 Beta registry 对该服务都没有可用提供者时，`zone-aware` 才能选择生产路，真实回落关系必须通过组合验收确认。

部署单含 `registration` 的服务表示它导出 Dubbo 提供者。`dubboServiceKey` 使用 `<接口>` 或 `<服务分组>/<接口>`，接口后还可以追加 `:<版本>`；省略服务分组和版本时，两者都按空字符串处理。对应的 Nacos 服务名固定为 `providers:<接口>:<版本>:<服务分组>`，因此默认空分组和空版本的名称以两个冒号结尾。这个服务分组是 Dubbo 服务自身的分组，不是 Nacos 的 `alphafrog-beta` 注册分组。一个容器导出多个接口时，`dubboServiceKey` 选择其中一个代表接口供控制器判断候选就绪，其余接口仍由服务进程正常注册；控制器不会逐项探测。没有 `registration` 的入口或纯消费服务仍填写一个全局唯一、符合接口名称格式的逻辑键，控制器只用它核对主 Beta 与泳道服务清单，不会向 Nacos 查询这个键。控制器向提供者服务进程注入以下参数，由 Dubbo 自注册时带入 Nacos：

- `alphafrog.deployment-id`
- `alphafrog.deployment-generation-id`
- `alphafrog.traffic-scope-id`
- `alphafrog.release-id`
- `alphafrog.instance-id`
- `zone=beta`

服务进程还必须使用 Dubbo 3.3.2 实际读取的 `DUBBO_IP_TO_REGISTRY` 与 `DUBBO_PORT_TO_REGISTRY`，把 Beta 机器可路由地址和当前宿主端口注册出去。控制器生成的 Beta registry 设置 `register=true`、`preferred=true`；生产 registry 设置 `register=false`，只用于回落订阅。应用原有的单注册中心提供者注册开关保持关闭，避免同一个服务同时向默认生产分组重复注册。

提供者候选使用最终泳道标签和 `zone=beta` 自注册，并可能立即收到流量；旧实例在停止前继续可选。控制器在候选容器健康后只读查询当前服务注册列表，确认候选地址和端口存在、健康、启用且权重大于零。查询不创建、修改或注销注册，也不保存 Nacos 实例副本；注册心跳和元数据由服务进程负责。没有 `registration` 的服务只用容器健康判断就绪。

## 5. 创建与更新

### 5.1 创建

创建部署时，控制器依次执行：

1. 校验部署单、端口、镜像、本机环境文件和全局状态版本。
2. 在全局状态中写入创建操作与候选计划。
3. 用确定的容器名、端口槽、部署身份和代际启动候选。
4. 控制器等待容器健康；提供者服务还要只读确认该地址和端口已经成为健康可选的 Nacos 实例，非提供者服务不执行这项查询。
5. 在一次全局状态替换中把候选提升为活动实例，服务进入 `STABLE`。

首次创建没有旧实例，不需要排空。

### 5.2 更新

除 frontend 外，更新保持旧实例继续服务，顺序固定为：

1. 旧活动实例继续服务。
2. 在另一端口槽启动候选；提供者候选使用最终身份、区和泳道标签自行注册。
3. 候选容器健康，并且提供者候选的地址和端口通过只读注册查询后，进入 `SWITCHING_TRAFFIC` 检查点。这个名称为兼容现有状态结构而保留，实际含义是“就绪事实已经持久化，等待提升本地角色”，控制器不会在此阶段写 Nacos。非提供者候选只检查容器健康。
4. 在一次全局状态替换中把候选提升为活动实例，把旧实例移入排空记录。
5. 向旧容器发送 `SIGTERM`。旧服务开始停止新准入并由 Dubbo 自行注销；Agent 在应用处理期限内继续按正常逻辑完成已经受理的工作，并在该期限结束前为本代仍未结束的 Run 写入明确失败。
6. Agent 使用容器期限中额外预留的时间完成 Dubbo 注销和进程退出。旧容器仍未在各自 `drainGraceSeconds` 内退出时，容器运行时才强制停止；随后控制器删除旧容器和 Compose 临时文件，服务回到 `STABLE`。

第 5 步触发服务自己的停止准入和注销流程。这是一条最终一致切换：候选健康后到旧实例自注销完成前，两代都可能收到新请求。控制器不写“默认路由指针”，也不查询或通过 RPC 修改 Agent Run。旧 Agent 先自然处理已经受理的工作，并在应用处理期限结束前为本代剩余 Run 写入明确失败。若本代收尾未能成功，`DeploymentGenerationReaper`（代际清扫器）第一次在 Nacos 找不到目标代际时开始计算确认期限；期限到达后仍找不到，并在写数据库前再次确认仍无注册，才分批补写失败。“分批”表示每轮数据库更新有数量上限，不承诺在固定时间内清完。

候选未就绪时控制器立刻记录 `CANDIDATE_NOT_READY` 并允许重试，候选容器按控制器 `failed-candidate-retain`（默认 120 秒）保留，到期或显式重试 / 删部署时再 `rm --force`。保留期内状态保存容器名，供按名读取 Docker 日志。提供者候选进程退出时由 Dubbo 自行注销，旧活动实例继续服务。Nacos 查询暂时失败只表示本轮无法确认候选就绪，控制器保留候选并继续等待原 `readinessDeadline`；期限内恢复可见后继续提升，超时则按普通的 `CANDIDATE_NOT_READY` 清理候选并允许重试。命名空间与控制器配置不一致时立即停止本次候选，但清理候选后仍允许删除部署。已经写入状态的候选在后续观察中若出现容器标识、地址或端口不一致，控制器停止自动操作并记录失败，等待人工核对后显式重试。显式重试复用候选时会从重试时刻重新获得一段完整的就绪等待窗口。控制器崩溃后依据操作阶段和已记录的容器事实继续，不重新创建已经记录的候选。

frontend 更新不走上面的蓝绿顺序。它是人直接访问的 HTTP 入口且不注册 Dubbo 提供者，蓝绿翻口后浏览器书签仍打旧端口，表现为入口连不上，因此控制器对 `serviceName` 为 `frontend` 的更新采用与生产发布同口 `force-recreate` 同类的同口替换：先把活动实例移入排空记录并停止旧容器（此时没有活动实例），排空结束后相位回到 `CREATING`，再按创建路径在第一只宿主端口拉起新实例。滚动期间入口短暂不可用，这是明确接受的边界；主 Beta frontend 的第一只端口固定为 18090。

## 6. 删除

删除一个部署时，每个服务执行。若目标是主 Beta，控制器先确认没有任何同服务的泳道实例、候选或排空实例；仍有泳道提供者时拒绝删除主 Beta，以免破坏官方回落链。

1. 持久化 `REMOVING_TRAFFIC` 检查点。
2. 把活动实例移入排空记录。
3. 发送 `SIGTERM`，由服务停止新准入并自行注销，控制器按该服务的 `drainGraceSeconds` 等待。
4. 自然退出或到期强停后，删除容器、临时文件和服务状态。

删除不等待 Agent Run 计数，也不取消业务 Run。旧服务完成自注销以后开始的新请求按官方路由落到允许的下一级；如果两级都没有服务提供者，则调用失败。

## 7. 全局状态

每个服务最多保存三个角色：

- `activeInstance`：控制器当前认定的主工作实例；
- `candidateInstance`：正在启动、等待就绪或等待本地角色提升的实例；提供者候选已经自行注册并可能收到流量；
- `drainingInstance`：已经安排停止的旧实例；停止信号发送和自注销完成前仍可能收到流量。

排空实例保存 `stopSignalRequestedAt` 和 `stopDeadline`，记录本次停止请求和该服务的容器期限。停止信号发送前先按 `drainGraceSeconds` 持久化一次截止时间；控制器重启或显式重试时只使用原截止时间计算剩余秒数，截止时间已到就立即强停，不能重新获得完整窗口。状态文件保存容器核对与候选注册探测所需的地址和端口，但这些字段不是业务路由表；业务选路仍以 Dubbo 与 Nacos 现场为准。状态文件不保存注册副本、路由版本或默认实例指针。

更新是否发生以服务内容摘要为准：活动实例的 `serviceSpecSha256` 与部署单目标摘要不同才进入更新，版本号升高但服务内容没变时保持当前容器。沙箱网关（`python-sandbox-gateway-service`）的实例记录额外保存 `httpUpstream`（同部署 `python-sandbox-service` 当时活动宿主口的地址和端口），它还按这份记录是否匹配沙箱活动口来决定是否更新：不匹配时，即使服务摘要没变也会把网关排进更新。同一部署里沙箱与网关同时待更新时，先滚沙箱、再滚网关，网关候选取到的是沙箱翻口后的新口。

服务操作阶段限定为：

- 创建：`STARTING_CANDIDATE`、`WAITING_CANDIDATE_READINESS`、`SWITCHING_TRAFFIC`；
- 更新：上述三项加 `DRAINING_PREVIOUS`；
- 删除：`REMOVING_TRAFFIC`、`DRAINING_ACTIVE`。

frontend 更新是操作阶段上的唯一例外：跳过候选阶段，提交后直接进入 `DRAINING_PREVIOUS`——先把占用第一只宿主端口的旧活动实例移入排空记录（此时 `activeInstance` 为空、`candidateInstance` 为空），排空完成后相位回到 `CREATING`，再按创建路径在同一只端口拉新。导出 Dubbo 提供者的服务保持先起候选、再切换、再排空的完整蓝绿。

一次部署只允许一个未完成操作。控制器串行执行操作，并在外部步骤后的状态写入前重新核对 `operationId` 和操作阶段。已经持久化的候选在就绪检查时，以确定容器名读取现场，并比较容器标识、地址和端口；完整容器标签和同部署其他容器属于人工排查信息。候选就绪阶段还只读确认目标地址和端口可见。发现已记录的三项容器事实不一致，或无法查询候选可见性时，控制器停止自动操作，不猜测成功。

## 8. 容器配置

控制器生成的 Compose 配置必须：

- 使用镜像引用（本地 tag 或摘要）并核对本机 Image ID；
- 注入部署标识、部署代际、泳道范围、发布标识和镜像摘要；
- 注入 `OTEL_SERVICE_NAME` 与包含部署、泳道、版本、提交和本地 Image ID 的五字段 `OTEL_RESOURCE_ATTRIBUTES`；
- 从控制器配置注入 OTLP HTTP 轨迹地址、协议和导出开关；生成 Compose 的 `environment` 对同名服务环境文件值具有更高优先级。服务环境变量先取环境文件的值，再由部署单中可选的 `environmentOverrides` 覆盖同名键，最后由控制器写入本次实例计算的部署身份、提供者端口和网关上游地址等键。省略 `environmentOverrides` 或设为空对象时，未由控制器计算的键继续使用环境文件中的值；
- 为 Java 服务只读挂载一份宿主机上已经校验的 OpenTelemetry Java Agent，并把启动参数追加到服务专用 JVM 参数之后；非 Java 服务不挂载 Java Agent；
- 为每个服务创建并挂载独立的 `<状态根目录>/data/logs/<serviceName>:/app/logs`，服务模板不得覆盖该目录或 Java Agent 的固定容器路径；
- 所有 Beta frontend 实例都启用入口打标；泳道名只注入给非主 Beta 的泳道 frontend，主 Beta frontend 不注入泳道名，作为共用入口改读请求头指定的泳道名；
- 使用显式且非空的宿主绑定地址、宿主端口、容器端口和 `SIGTERM`；控制器不限制绑定地址和可路由地址必须写成 IP 字面量；
- 配置 Spring 与 Dubbo 的有序关闭期限；`agent-langchain-service` 使用 0 秒 Spring 后续等待和 5 秒 Dubbo 静态上限，应用代码不得在运行时改写这两个框架的生命周期对象；
- 配置同一台 Nacos 的 Beta、生产两路逻辑注册，分别带 `zone=beta`、`zone=prod`，Beta 路为 `preferred=true`，生产路只订阅；不写 `dubbo.consumer.cluster`，多注册中心外层合并集群由 Dubbo 默认给 `zone-aware`，单注册中心内部保持默认 `failover`；含 `registration` 的服务允许向 Beta 路自注册，不含该字段的服务只订阅；
- 为提供者服务注入 Beta 机器的可路由地址与宿主端口，并把部署、代际、发布、实例、区和泳道标签作为 Dubbo 提供者参数；非提供者服务不注入提供者参数；
- 含 HTTP 上游的网关由控制器注入 `AF_SANDBOX_SERVICE_URL`，值为同部署 `python-sandbox-service` 当前活动宿主口（沙箱还没有活动实例时用其部署单的第一只宿主口与机器可路由地址）；该口变化后控制器重建网关；

控制器在启动容器前执行 `docker compose config --quiet`，配置无法解析时拒绝启动。静态校验包括部署单 Schema 与端口查重，以及禁止把整份生产 `.env` 当作服务环境文件或数据卷。每个服务必须配置一份已经存在的普通环境文件。部署单提供 `runtimeConfigSha256` 时，控制器还会比较环境文件的 SHA-256 摘要。控制器不解析 Compose 展开结果来重复检查由自身生成的每个字段。

## 9. 重启恢复

控制器重启后先读取并校验部署单与全局状态，再由后台协调按保存的阶段继续：

- 候选计划存在但容器不存在：按确定名称继续创建。
- 候选容器已经按确定名称存在：继续等待容器健康；提供者服务还要等待自注册端点可见，然后提升候选。
- 服务处于切换检查点：按持久状态提升候选并把旧实例移入排空记录，不创建第二个候选。
- 服务处于排空阶段：旧容器存在则按原截止时间继续停止，不存在则清理记录。
- 候选可见性查询暂时失败：保留候选并在原就绪期限内继续探测；期限内恢复则继续，超时按普通候选未就绪处理。

状态文件不复制 Nacos 现场。它只说明控制器准备做什么和已经确认到哪一步。
启动时校验部署单、状态和静态机器与文件配置，机器的绑定地址和可路由地址必须非空，Docker host 只接受 `unix`、`tcp` 或 `ssh` 协议。控制器不扫描 Docker 容器现场。后台按当前持久操作检查目标容器。候选就绪阶段比较已保存的容器标识、地址和端口；排空与删除阶段检查目标容器是否仍在运行或存在。

## 10. 验收

至少覆盖以下行为：

- 主 Beta 提供者自注册不带 `dubbo.tag`，泳道提供者自注册的 `dubbo.tag` 等于泳道名；提供者服务使用标准注册地址和宿主端口，并带正确部署身份与 `zone=beta`。frontend 等非提供者服务省略 `registration` 字段，也不注入提供者注册参数。
- 候选健康且提供者注册可见后才提升；非提供者候选只检查容器健康。候选失败时旧实例仍可用，提供者候选与旧实例短暂并存是明确接受的边界。
- 更新在候选就绪后提升本地角色并正常停止旧容器；状态文件不含注册镜像或默认路由字段。
- frontend 更新先停止占用第一只宿主端口的旧实例，再在同一只端口拉起新实例；主 Beta frontend 固定使用 18090，滚动期间入口允许短暂不可用，再次滚动也不翻口。
- 删除先把活动实例移入排空记录，再发送停止信号让服务自行注销；控制器全程不查询 Run。
- 所有服务共享同一应用处理期限，容器期限不得短于应用处理期限；Agent 还要额外预留 5 秒完成注销和退出。排空到期后可以强停，Agent 的 Run 自然处理、失败写入、执行器停止、Dubbo 关闭与 Spring 生命周期不能形成串行重复等待。
- 泳道服务在控制器状态中缺少主 Beta 活动实例时不能创建；存在泳道实例时不能删除同服务主 Beta。
- 同一台 Nacos 的两路消费配置、两个 zone、Beta `preferred=true` 进入有效 Compose 配置，且不出现 `dubbo.consumer.cluster`（外层合并集群由 Dubbo 多注册中心默认给 `zone-aware`）。
- 控制器重启时能按确定容器名继续候选健康确认、角色提升和排空；停止截止时间不因重启或重试延长，也不创建重复候选。
- Nacos 查询失败或候选端点不可见时不提升候选；控制器不得调用注册、改权重或注销接口。

Schema、单元测试和静态 Compose 渲染不能证明真实 Nacos 的标签选择、Dubbo 同区回落、跨机网络和 Docker 信号时序。获准环境的组合验收必须实际观察“泳道→主 Beta→生产”回落、候选失败保持旧服务、自然排空和期限强停。
