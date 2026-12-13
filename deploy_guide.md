实际上的作者：Qwen2.5-Max（❤️Qwen Chat）


### AlphaFrog-Micro 部署指南
#### 第一部分：构建境内数据服务

本部分将指导您完成 **AlphaFrog-Micro** 项目中境内数据服务的构建流程。境内数据服务包括以下模块：
- 场内资产服务 (`onExchangeAssetService`，Dubbo 端口 50055)
- 场外资产服务 (`offExchangeAssetService`，Dubbo 端口 50052)
- 境内数据爬取服务 (`domesticFetchService`)
- 接受请求的服务端 (`frontend`)

以下是详细的打包步骤，请确保您已经安装并配置好 Maven 环境，并且具备对项目的访问权限。

---

#### **1. 准备工作**
在开始打包之前，请确保以下条件已满足：
- 您已经克隆了项目代码到本地，并切换到 `<项目根目录>`。
- 您的 Maven 环境已正确配置，且能够正常执行 `mvn` 命令。
- 您具备对 `common` 等公共依赖模块的访问权限，因为这些模块是所有服务的公共依赖；下面的构建命令会用 `-am` 自动带上它们。

---

#### **2. 打包流程**

##### **2.1 清理项目**
在项目根目录下执行以下命令，清理之前的编译和打包结果：
```bash
mvn clean
```
该命令会删除 `target` 目录以及所有生成的临时文件，确保后续操作在一个干净的环境中进行。

---

##### **2.2 编译打包模块**
接下来，针对每个境内数据服务模块，分别执行编译打包操作。以下是各模块的编译打包命令：

###### **2.2.1 场内资产服务 (onExchangeAssetService)**
```bash
mvn -pl onExchangeAssetService -am package
```
- `-pl` 参数指定了需要编译打包的模块，这里只写 `onExchangeAssetService`。
- `-am` 参数会把它依赖的 `common`、`onExchangeAssetApi`、`market-persistence` 等模块一起构建，不需要再手写依赖模块。

###### **2.2.2 场外资产服务 (offExchangeAssetService)**
```bash
mvn -pl offExchangeAssetService -am package
```

###### **2.2.3 境内数据爬取服务 (domesticFetchService)**
```bash
mvn -pl domesticFetchService -am package
```

###### **2.2.4 接受请求的服务端 (frontend)**
```bash
mvn -pl frontend -am package
```

---

##### **2.3 安装模块**
打包完成后，需要将模块安装到本地 Maven 仓库，以便后续使用。以下是各模块的安装命令：

###### **2.3.1 场内资产服务 (onExchangeAssetService)**
```bash
mvn -pl onExchangeAssetService -am install
```

###### **2.3.2 场外资产服务 (offExchangeAssetService)**
```bash
mvn -pl offExchangeAssetService -am install
```

###### **2.3.3 境内数据爬取服务 (domesticFetchService)**
```bash
mvn -pl domesticFetchService -am install
```

###### **2.3.4 接受请求的服务端 (frontend)**
```bash
mvn -pl frontend -am install
```

---

#### **3. 验证打包结果**
执行完上述步骤后，您可以通过以下方式验证打包是否成功：
1. 检查本地 Maven 仓库（通常位于 `~/.m2/repository`）中是否存在对应的 `.jar` 文件。
2. 如果需要进一步验证，可以尝试运行单元测试或启动服务以确认功能正常。

---

#### **4. 注意事项**
- 在执行 `mvn package` 或 `mvn install` 时，如果遇到依赖问题，请确认命令带了 `-am`，让 Maven 一并构建 `common` 等公共依赖模块。
- 如果某些模块的代码未公开或需要额外授权，请确保您已获取相关权限。
- 若项目中存在敏感信息（如 `<数据库连接字符串>` 或 `<API密钥>`），请确保这些信息已正确配置在环境变量或配置文件中。

---

通过以上步骤，您已完成 **AlphaFrog-Micro** 境内数据服务的构建工作。


#### 第二部分：境内数据服务打包为 Docker 镜像

本部分将指导您完成 **AlphaFrog-Micro** 项目中境内数据服务的 Docker 镜像打包流程。通过将服务打包为 Docker 镜像，您可以更方便地进行容器化部署和管理。

---

#### **1. 准备工作**

在开始打包之前，请确保以下条件已满足：
- 您已经完成了第一部分的境内数据服务打包，并生成了对应的 `.jar` 文件。
- 您已经安装并配置好 Docker 环境，并且能够正常执行 `docker` 命令。
- 确保proxy已正确配置。

---

#### **2. 配置代理**

由于某些基础镜像可能需要从外部仓库拉取，建议您提前配置好魔法以避免网络问题。

---

#### **3. 打包 Docker 镜像**

##### **3.1 运行打包脚本**
在项目根目录下，运行以下命令以打包所有境内数据服务的 Docker 镜像：
```bash
bash build_all_images.sh
```

该脚本会依次调用每个模块的 `docker_build.sh` 脚本，完成镜像的构建。以下是 `build_all_images.sh` 的具体内容：
```bash
bash domesticFetchService/docker_build.sh
bash onExchangeAssetService/docker_build.sh
bash offExchangeAssetService/docker_build.sh
bash adminService/docker_build.sh
bash portfolioService/docker_build.sh
bash agentLangchainService/docker_build.sh
bash externalInfoService/docker_build.sh
bash pythonSandboxService/docker_build.sh
bash pythonSandboxGatewayService/docker_build.sh
bash frontend/docker_build.sh
```

---

##### **3.2 单个模块的打包流程**
以 `frontend` 模块为例，以下是其 `docker_build.sh` 脚本的内容及说明：
```bash
export https_proxy=http://127.0.0.1:7890 http_proxy=http://127.0.0.1:7890 all_proxy=socks5://127.0.0.1:7890

docker build \
  --build-arg http_proxy=http://127.0.0.1:7890 \
  --build-arg https_proxy=http://127.0.0.1:7890 \
  -t alphafrog-micro-frontend:latest \
  ./frontend
```

###### **3.2.1 参数说明**
- `--build-arg`：传递代理参数到 Docker 构建过程中，用于解决基础镜像拉取时的网络问题。
- `-t`：指定生成的镜像名称和标签。例如，`alphafrog-micro-frontend:latest` 表示镜像名为 `alphafrog-micro-frontend`，标签为 `latest`。
- `./frontend`：指定 Dockerfile 所在的路径。

其他模块（如 `domesticFetchService`、`onExchangeAssetService` 等）的打包流程与此类似，只是镜像名称和路径不同。

---

#### **4. 验证镜像**

执行完上述步骤后，您可以通过以下方式验证镜像是否成功生成：

1. 查看本地 Docker 镜像列表：
   ```bash
   docker images
   ```
   您应该能够看到类似以下输出：
   ```
   REPOSITORY                                  TAG       IMAGE ID       CREATED          SIZE
   alphafrog-micro-frontend                    latest    abcdef123456   10 minutes ago   500MB
   alphafrog-micro-on-exchange-asset-service   latest    ghijkl789012   10 minutes ago   500MB
   alphafrog-micro-off-exchange-asset-service  latest    mnopq3456789   10 minutes ago   500MB
   ...
   ```



---

通过以上步骤，您已完成 **AlphaFrog-Micro** 境内数据服务的 Docker 镜像打包工作。


#### 第三部分：境内数据服务上线

本部分将指导您完成 **AlphaFrog-Micro** 境内数据服务的上线流程。通过容器化部署，您可以快速启动并运行所有服务。

---

#### **1. 准备工作**

在开始上线之前，请确保以下条件已满足：
- 您已经完成了第二部分的 Docker 镜像打包，并生成了所有服务的镜像。
- 您已经准备好以下基础设施：
    - **Nacos**：用于服务注册与配置管理。请参考 [Nacos 官方文档](https://nacos.io/) 进行安装和配置。
    - **PostgreSQL 数据库**：用于存储服务所需的数据。
    - **RabbitMQ**：用于消息队列通信。

此外，请确保您已拉取了 `alphafrog-micro-deploy` 仓库：
```bash
git clone https://github.com/WillBuyingFrog/alphafrog-micro-deploy
```

---

#### **2. 初始化数据库**

在 PostgreSQL 数据库中运行初始化脚本以创建所需的表结构和初始数据：

1. 进入 `alphafrog-micro-deploy` 仓库的 `ddl` 文件夹：
   ```bash
   cd alphafrog-micro-deploy/ddl
   ```

2. 执行 `sql_init.sql` 脚本：
   ```bash
   psql -h <your_db_host> -p <your_db_port> -U <your_db_user> -d <your_db_name> -f sql_init.sql
   ```
    - 替换 `<your_db_host>`、`<your_db_port>`、`<your_db_user>` 和 `<your_db_name>` 为您的实际数据库信息。
    - 如果需要密码验证，请输入对应的数据库密码。

---

#### **3. 配置服务上线脚本**

进入 `sh_example` 文件夹，根据您的环境信息填写每个服务的上线脚本。以下是具体步骤：

##### **3.1 修改单个服务的上线脚本**
以境内数据爬取服务（`domesticFetchService`）为例，以下是其上线脚本的内容及说明：

```bash
#! /bin/bash
app_name='alphafrog-micro-domestic-fetch-service'
# 检查容器是否正在运行
if [ "$(docker ps -q -f name=${app_name})" ]; then
    # 停止正在运行的容器
    docker stop ${app_name}
fi
# 检查容器是否存在
if [ "$(docker ps -a -q -f name=${app_name})" ]; then
    # 删除存在的容器
    docker rm ${app_name}
fi
docker run -d  -p 20082:20082 --name ${app_name} \
-e TZ=Asia/Shanghai \
-e AF_DB_MAIN_HOST="myhost" \
-e AF_DB_MAIN_PORT="myport" \
-e AF_DB_MAIN_USER="myuser" \
-e AF_DB_MAIN_PASSWORD="mypassword" \
-e AF_DB_MAIN_DATABASE="mydatabase" \
-e AF_RABBITMQ_HOST="myrabbitmqhost" \
-e AF_RABBITMQ_PORT="5672" \
-e AF_RABBITMQ_USER="myrabbitmquser" \
-e AF_RABBITMQ_PASS="myrabbitmqpass" \
-e NACOS_ADDRESS="myaddress" \
-e TUSHARE_TOKEN="mytoken" \
${app_name}
```

###### **3.1.1 参数说明**
- `app_name`：服务名称，必须与镜像名称一致。
- `-p 20082:20082`：映射容器端口到主机端口，`20082` 是固定值，请勿修改。
- `-e`：设置环境变量，以下是各变量的含义：
    - `TZ=Asia/Shanghai`：时区设置为上海时间。
    - `AF_DB_MAIN_*`：PostgreSQL 数据库的连接信息，请替换为您实际的数据库地址、端口、用户名、密码和数据库名。
    - `AF_RABBITMQ_HOST`：RabbitMQ 的主机地址。
    - `AF_RABBITMQ_PORT`：RabbitMQ 的端口（默认 5672）。
    - `AF_RABBITMQ_USER`：RabbitMQ 的用户名。
    - `AF_RABBITMQ_PASS`：RabbitMQ 的密码。
    - `NACOS_ADDRESS`：Nacos 的地址（如 `http://nacos-server:8848`）。
    - `TUSHARE_TOKEN`：Tushare API 的 Token（如果使用该功能）。

##### **3.2 配置其他服务**
重复上述步骤，依次修改 `sh_example` 文件夹中其他服务的上线脚本（如 `onExchangeAssetService`、`offExchangeAssetService` 等）。注意每个服务的 `app_name` 和端口可能不同，请根据实际情况调整。

##### **3.3 批量上线脚本说明**
- `start_all.sh`：用于批量启动所有服务。无需修改，默认会调用 `sh_example` 文件夹中的所有单个服务脚本。
- `stop_all.sh`：用于批量停止所有服务。同样无需修改。

---

#### **4. 可选配置：Docker Network**

为了提高服务间的网络通信效率，建议您为所有服务配置一个统一的 Docker 网络，以方便alphaFrog服务与Nacos等服务通信。以下是一个可能的操作步骤：

1. 创建 Docker 网络：
   ```bash
   docker network create alphafrog-network
   ```

2. 在每个服务的上线脚本中添加以下参数：
   ```bash
   --network alphafrog-network
   ```
   示例：
   ```bash
   docker run -d -p 20082:20082 --name ${app_name} \
   --network alphafrog-network \
   -e TZ=Asia/Shanghai \
   ...
   ```

通过配置 Docker 网络，可以避免服务间的连接问题（如 DNS 解析失败或网络延迟）。当然，若您已经有现成的 Docker 网络，那么直接让AlphaFrog各服务加入也可以。

---

#### **5. 启动服务**

完成所有配置后，运行以下命令以启动所有服务：
```bash
bash start_all.sh
```

该脚本会依次执行 `sh_example` 文件夹中的每个服务上线脚本，启动所有境内数据服务。

---

#### **6. 验证服务状态**

1. 查看运行中的容器：
   ```bash
   docker ps
   ```
   您应该能够看到类似以下输出：
   ```
   CONTAINER ID   IMAGE                                    COMMAND                  CREATED          STATUS          PORTS                    NAMES
   abcdef123456   alphafrog-micro-domestic-fetch-service   "java -jar app.jar"     1 minute ago     Up 1 minute     0.0.0.0:20082->20082/tcp alphafrog-micro-domestic-fetch-service
   ghijkl789012   alphafrog-micro-on-exchange-asset-service  "java -jar app.jar"    1 minute ago     Up 1 minute     0.0.0.0:50055->50055/tcp alphafrog-micro-on-exchange-asset-service
   mnopq3456789   alphafrog-micro-off-exchange-asset-service "java -jar app.jar"    1 minute ago     Up 1 minute     0.0.0.0:50052->50052/tcp alphafrog-micro-off-exchange-asset-service
   ...
   ```

2. 访问 Nacos 控制台，确认所有服务均已成功注册。

---

#### **7. 注意事项**

- **端口冲突**：确保主机上的端口未被占用，尤其是 `20082` 等固定端口。
- **环境变量**：请仔细检查每个服务的环境变量配置，确保无误。
- **日志查看**：如果某个服务启动失败，可以通过以下命令查看日志：
  ```bash
  docker logs <container_name>
  ```
- **批量停止**：如果需要停止所有服务，可以运行：
  ```bash
  bash stop_all.sh
  ```

---

通过以上步骤，您已完成 **AlphaFrog-Micro** 境内数据服务的上线工作。
