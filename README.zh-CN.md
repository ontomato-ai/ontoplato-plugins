# OntoPlato 插件仓

[English](README.md)

[OntoPlato](https://github.com/ontomato-ai/OntoPlato) 官方外部插件仓库。

插件以独立子目录的形式放进部署目录，由 OntoPlato 启动时通过独立类加载器加载，无需修改或重新构建产品镜像。

## 数据适配器插件（`adapters/`）

OntoPlato 内置开放数据源适配器，并通过标准 Java SPI（`io.ontomato.dataengine.dataAdapter.DataAdapterProvider`）加载外部数据适配器插件。本仓库维护以下三款外部数据适配器；厂商 JDBC 驱动不提交进仓库，而是在本地构建时由 Maven 从 Maven Central 自动下载：

| 适配器 | 目标数据库 | 模块路径 | 版本 | 厂商 JDBC 驱动（Maven Central） |
| --- | --- | --- | --- | --- |
| `dm` | 达梦（DM） | `adapters/dm` | `1.0.1` | `com.dameng:DmJdbcDriver18:8.1.3.140` |
| `db2` | IBM DB2 | `adapters/db2` | `1.0.1` | `com.ibm.db2:jcc:11.5.9.0` |
| `oracle` | Oracle Database | `adapters/oracle` | `1.0.1` | `com.oracle.database.jdbc:ojdbc8:21.15.0.0` |

## 身份认证插件（`identity/`）

OntoPlato 产品本身仅内置本地账号登录，外部身份认证与目录同步均通过标准 Java SPI（`io.ontomato.dataengine.identity.spi.IdentityPlugin`）以部署目录 JAR 的形态加载：

| 插件 | 默认插件 ID | 模块路径 | 版本 | 能力 | 运行时依赖 |
| --- | --- | --- | --- | --- | --- |
| `ldap` | `standard-ldap` | `identity/ldap` | `1.0.0` | `password` | 无（仅使用 JDK JNDI） |
| `wecom` | `wecom` | `identity/wecom` | `1.0.1` | `redirect`、`directory` | `com.google.code.gson:gson:2.11.0`（已打入离线 `.tar.gz`） |

配置项与 `identity-plugins.yaml` 示例见 [identity/ldap/README.md](identity/ldap/README.md) 与 [identity/wecom/README.zh-CN.md](identity/wecom/README.zh-CN.md)。

> **`wecom` 版本兼容说明：** `wecom` `1.0.1` 要求 OntoPlato 的 `IdentityPlugin.BeginRequest` 包含 `userAgent()`（已在 `OntoPlato` `develop` 及之后切出的发行版中提供；在此之前的旧 `api1` 构建不兼容）。在该改动合入 `OntoPlato` `main` 之前，请使用 `--product-ref develop` 本地构建，并仅在 `main` 已包含该改动后再打 `wecom-v*` 发布标签。

每款插件在各自模块的 `pom.xml` 中独立维护 `<version>`。

## 本地构建

环境要求：Java 21+、Git、Python 3，以及访问 GitHub 和 Maven Central 的网络。

`scripts/build-plugin.sh` 会按 `--product-ref` 从 [OntoPlato](https://github.com/ontomato-ai/OntoPlato) 浅克隆目标版本源码，编装 `io.ontomato:data-engine-core`，运行单测，并产出架构无关（`amd64` / `arm64` 通用）的完整插件目录与离线包。同一份脚本同时支持本仓的 `adapters/`、`identity/` 以及仓外的自定义/私有插件目录：

```bash
# 对着 OntoPlato main 一次构建全部适配器与身份插件
bash scripts/build-plugin.sh all --product-ref main --out ./dist

# 仅构建标准 LDAP 或企业微信身份插件
bash scripts/build-plugin.sh ldap --product-ref main --out ./dist/identity
bash scripts/build-plugin.sh wecom --product-ref develop --out ./dist/identity

# 对着指定 OntoPlato 标签仅构建达梦适配器
bash scripts/build-plugin.sh dm --product-ref v5.0.0-preview.5 --out ./dist/adapters

# 构建仓外的自定义或私有插件目录（须含 pom.xml）
bash scripts/build-plugin.sh /path/to/custom-plugin --product-ref main --out ./dist/identity

# 仅编装核心接口并运行单测，不产出目录与压缩包
bash scripts/build-plugin.sh all --product-ref main --test-only
```

脚本会为每款构建的插件产出：

- `<out>/<plugin-id>/`：可直接放进部署目录的插件子目录，内含：
  - `<artifactId>-<version>-api<N>.jar`（含 Java SPI 登记与 `OntoPlato-Adapter-Api-Version` 或 `OntoPlato-Identity-Api-Version` 清单头）
  - 独立存放的运行时依赖 JAR（如数据适配器的厂商 JDBC 驱动；标准 LDAP 无外部运行时依赖）
- `<out>/<artifactId>-<version>-api<N>.tar.gz`：解压即得 `<plugin-id>/` 子目录的离线交付包

使用 `all` 同时构建两类插件时，产物分别位于 `<out>/adapters/` 与 `<out>/identity/` 下。

## 安装到部署目录

每个插件必须独占 `<部署目录>/backend_data/adapters/`（数据适配器）或 `<部署目录>/backend_data/identity-plugins/`（身份插件）下的一个子目录；直接散落在父目录根下的 JAR 会被忽略。

### 数据适配器

#### 方式一：使用本地构建产出的离线包（已含厂商驱动）

```bash
mkdir -p <部署目录>/backend_data/adapters
tar -xzf ./dist/adapters/ontoplato-adapter-dm-1.0.1-api1.tar.gz -C <部署目录>/backend_data/adapters/
cd <部署目录> && docker compose restart data-engine
```

#### 方式二：使用 GitHub Release 产物

数据适配器的 GitHub Release 附件**只包含适配器插件 JAR**，不包含厂商 JDBC 驱动：

1. 从 [Releases](https://github.com/ontomato-ai/ontoplato-plugins/releases) 下载 `ontoplato-adapter-<name>-<version>-api<N>.jar`。
2. 按上表坐标从 Maven Central 或数据库厂商处获取对应的 JDBC 驱动 JAR。
3. 将两个 JAR 一并放进 `<部署目录>/backend_data/adapters/<name>/` 并重启 `data-engine`。

### 身份插件（标准 LDAP、企业微信）

1. 将本地构建或 GitHub Release 中的离线包解压到 `backend_data/identity-plugins/`（含运行时依赖的插件如 `wecom` 请务必使用 `.tar.gz` 完整离线包）：

```bash
mkdir -p <部署目录>/backend_data/identity-plugins
tar -xzf ./dist/identity/ontoplato-identity-ldap-1.0.0-api1.tar.gz -C <部署目录>/backend_data/identity-plugins/
# 或企业微信插件：
tar -xzf ./dist/identity/ontoplato-identity-wecom-1.0.1-api1.tar.gz -C <部署目录>/backend_data/identity-plugins/
```

2. 在 `<部署目录>/backend_data/identity-plugins.yaml` 中登记插件与现场 `settings`（详见 [identity/ldap/README.md](identity/ldap/README.md) 或 [identity/wecom/README.zh-CN.md](identity/wecom/README.zh-CN.md)），将凭据写入 `<部署目录>/.env`，并确认 `ONTOMATO_IDENTITY_PLUGINS_CONFIG=/deploy/identity-plugins.yaml`。
3. 改动 `.env` 后执行 `docker compose up -d --force-recreate data-engine` 重建后端容器；仅改 YAML 或 JAR 时执行 `docker compose restart data-engine`。

### 卸载

删除 `backend_data/adapters/<name>/` 或 `backend_data/identity-plugins/<id>/` 子目录（身份插件同时从 `identity-plugins.yaml` 移除登记项）后重启 `data-engine`。

## 按接口版本号判断兼容

插件不按产品小版本号绑定，而是按整数**接口版本号**（`DataAdapterPluginApi.VERSION` 或 `IdentityPluginApi.VERSION`，当前均为 `1`）匹配。只要接口版本号未变，已构建的插件在产品升级后可直接继续使用，无需重新构建。

1. 查看插件 JAR 声明的接口版本号：

```bash
# 数据适配器
unzip -p ontoplato-adapter-dm-1.0.1-api1.jar META-INF/MANIFEST.MF | grep -E 'OntoPlato-Adapter-Api-Version|Implementation-Version'

# 身份插件
unzip -p ontoplato-identity-ldap-1.0.0-api1.jar META-INF/MANIFEST.MF | grep -E 'OntoPlato-Identity-Api-Version|Implementation-Version'
```

2. 查看部署所用 `ontoplato-data-engine` 镜像期望的接口版本号：

```bash
docker inspect --format 'adapter={{ index .Config.Labels "io.ontomato.adapter-api-version" }} identity={{ index .Config.Labels "io.ontomato.identity-api-version" }}' <data-engine镜像>
```

两个整数一致即兼容。如果插件缺少对应清单头或与运行中的后端版本不一致，OntoPlato 会在启动时跳过该插件子目录并打印明确报错原因，不影响其他插件或后端正常启动。

## 版本管理与 CI / Release

- **CI**：每次向 `main` 推送或提交 PR 时，自动对着 `ontomato-ai/OntoPlato` 的 `develop` 分支构建并运行全部适配器与身份插件的单测，产品接口一有破坏性改动就能发现。
- **Release**：推送 `<插件名>-v<版本>` 标签（例如 `dm-v1.0.1` 或 `ldap-v1.0.0`，须与对应模块 `pom.xml` 中的 `<version>` 一致）时，自动对着 OntoPlato `main` 构建测试并发布 GitHub Release；适配器附件仅放插件 JAR（不附带厂商驱动），身份插件附带插件 JAR 与离线压缩包。

## 开源协议

本仓库采用标准 [Apache License 2.0](LICENSE) 开源协议。本地构建时从 Maven Central 下载的第三方厂商 JDBC 驱动遵循各自厂商的许可协议。
