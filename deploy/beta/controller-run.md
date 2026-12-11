# 测试机部署运行说明

仓库内的 Java 模块 `betaDeploymentController` 已删除。测试机上的业务服务由宿主机编排器（接待命令 `af-beta`）按当前 Beta 部署文档拉起，不再构建、安装或启动该 Java 控制器。生产机器不运行测试机编排。

## 当前入口

- 开发机调用测试机：`deploy/beta/af-beta-remote.sh`。SSH 受限配置见 `deploy/beta/af-beta-ssh-setup.md`。
- 测试机基础设施容器：仓库根目录的 `docker-compose.beta.yml`（Redis、RabbitMQ、Meilisearch、Qdrant、otel-collector）。业务服务不写进该 compose 文件。
- 部署单、流量治理与注册约定：`deploy/beta/beta-deployment-traffic-governance-contract.md`。

本文件不再描述如何构建或安装 `betaDeploymentController.jar`。观测 Java Agent、服务环境文件和目录权限仍按 `deploy/otel/` 与 `deploy/beta/` 下的现有示例准备。
