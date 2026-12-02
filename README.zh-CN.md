# OntoPlato 插件仓

[English](README.md)

[OntoPlato](https://github.com/ontomato-ai/OntoPlato) 官方外部插件仓库。

插件以独立子目录的形式放进部署目录，由 OntoPlato 启动时通过独立类加载器加载，无需修改或重新构建产品镜像。

## 数据适配器插件（`adapters/`）

OntoPlato 内置开放数据源适配器，并通过标准 Java SPI（`io.ontomato.dataengine.dataAdapter.DataAdapterProvider`）加载外部数据适配器插件。本仓库维护以下三款外部数据适配器；厂商 JDBC 驱动不提交进仓库，而是在本地构建时由 Maven 从 Maven Central 自动下载：

| 适配器 | 目标数据库 | 模块路径 | 版本 | 厂商 JDBC 驱动（Maven Central） |
| --- | --- | --- | --- | --- |
| `dm` | 达梦（DM） | `adapters/dm` | `1.0.0` | `com.dameng:DmJdbcDriver18:8.1.3.140` |
| `db2` | IBM DB2 | `adapters/db2` | `1.0.0` | `com.ibm.db2:jcc:11.5.9.0` |
| `oracle` | Oracle Database | `adapters/oracle` | `1.0.0` | `com.oracle.database.jdbc:ojdbc8:21.15.0.0` |

每款适配器在各自的 `adapters/<name>/pom.xml` 中独立维护 `<version>`。

## 本地构建

环境要求：Java 21+、Git、Python 3，以及访问 GitHub 和 Maven Central 的网络。

`scripts/build-adapter.sh` 会按 `--product-ref` 从 [OntoPlato](https://github.com/ontomato-ai/OntoPlato) 浅克隆目标版本源码，编装 `io.ontomato:data-engine-core`，运行适配器单测，并产出架构无关（`amd64` / `arm64` 通用）的完整插件目录与离线包：

```bash
# 对着 OntoPlato main 一次构建全部三款适配器
bash scripts/build-adapter.sh all --product-ref main --out ./dist/adapters

# 对着指定 OntoPlato 标签或提交仅构建达梦适配器
bash scripts/build-adapter.sh dm --product-ref v5.0.0-preview.5 --out ./dist/adapters

# 仅编装核心接口并运行单测，不产出目录与压缩包
bash scripts/build-adapter.sh all --product-ref main --test-only
```

脚本会在 `--out` 下为每款适配器产出：

- `<out>/<name>/`：可直接用于离线现场的插件子目录，内含：
  - `ontoplato-adapter-<name>-<version>-api<N>.jar`（含 Java SPI 登记与 `OntoPlato-Adapter-Api-Version` 清单头）
  - 从 Maven Central 下载的对应厂商 JDBC 驱动 JAR（原样保留为独立 JAR，不重打包以免破坏驱动签名）
- `<out>/ontoplato-adapter-<name>-<version>-api<N>.tar.gz`：解压即得 `<name>/` 子目录的离线交付包

## 安装到部署目录

每个插件必须独占 `<部署目录>/backend_data/adapters/` 下的一个子目录（容器内挂载路径 `/deploy/adapters/`）。直接散落在 `backend_data/adapters/` 根目录下的 JAR 会被忽略。

### 方式一：使用本地构建产出的离线包（已含厂商驱动）

```bash
mkdir -p <部署目录>/backend_data/adapters
tar -xzf ./dist/adapters/ontoplato-adapter-dm-1.0.0-api1.tar.gz -C <部署目录>/backend_data/adapters/
cd <部署目录> && docker compose restart datarag
```

### 方式二：使用 GitHub Release 产物

GitHub Release 附件**只包含适配器插件 JAR**，不包含厂商 JDBC 驱动：

1. 从 [Releases](https://github.com/ontomato-ai/ontoplato-plugins/releases) 下载 `ontoplato-adapter-<name>-<version>-api<N>.jar`。
2. 按上表坐标从 Maven Central 或数据库厂商处获取对应的 JDBC 驱动 JAR。
3. 将两个 JAR 一并放进 `<部署目录>/backend_data/adapters/<name>/`：

```text
<部署目录>/backend_data/adapters/
└── dm/
    ├── ontoplato-adapter-dm-1.0.0-api1.jar
    └── DmJdbcDriver18-8.1.3.140.jar
```

4. 重启数据引擎：

```bash
cd <部署目录> && docker compose restart datarag
```

### 卸载

删除 `<部署目录>/backend_data/adapters/<name>/` 子目录后重启 `datarag`。

## 按接口版本号判断兼容

数据适配器插件不按产品小版本号绑定，而是按**适配器接口版本号**（`DataAdapterPluginApi.VERSION`，当前为 `1`）匹配。只要产品没有对适配器接口做破坏性变更，已构建的插件在产品升级后可直接继续使用，无需重新构建。

1. 查看插件 JAR 声明的接口版本号：

```bash
unzip -p ontoplato-adapter-dm-1.0.0-api1.jar META-INF/MANIFEST.MF | grep -E 'OntoPlato-Adapter-Api-Version|Implementation-Version'
```

2. 查看部署所用 `ontoplato-data-engine` 镜像期望的接口版本号：

```bash
docker inspect --format '{{ index .Config.Labels "io.ontomato.adapter-api-version" }}' <data-engine镜像>
```

两个整数一致即兼容。如果插件缺少 `OntoPlato-Adapter-Api-Version` 清单头或与运行中的后端版本不一致，OntoPlato 会在启动时跳过该插件子目录并打印明确报错原因，不会影响其他适配器或后端正常启动。

## 版本管理与 CI / Release

- **CI**：每次向 `main` 推送或提交 PR 时，自动对着 `ontomato-ai/OntoPlato` 的 `develop` 分支构建并运行三款适配器的单测，产品接口一有破坏性改动就能发现。
- **Release**：推送 `<适配器名>-v<版本>` 标签（例如 `dm-v1.0.0`，须与 `adapters/<适配器名>/pom.xml` 中的 `<version>` 一致）时，自动对着 OntoPlato `main` 构建测试并发布 GitHub Release，附件仅放适配器 JAR，不附带厂商驱动。

## 开源协议

本仓库采用标准 [Apache License 2.0](LICENSE) 开源协议。本地构建时从 Maven Central 下载的第三方厂商 JDBC 驱动遵循各自厂商的许可协议。
