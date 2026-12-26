# OntoPlato 插件仓

[English](README.md)

[OntoPlato](https://github.com/ontomato-ai/OntoPlato) 官方外部插件仓库。

插件以独立子目录的形式放进部署目录，由 OntoPlato 启动时通过独立类加载器加载，无需修改或重新构建产品镜像。

## 分支与版本对应

- `develop`：对接 OntoPlato `develop`，三款数据适配器支持 Interface 读。
- `release/5.0`：对接 OntoPlato `release/5.0`，与 `develop` 保持一致，三款数据适配器同样支持 Interface 读。
- `release/4.x`：保留无 Interface 声明和实现的旧契约适配器版本。
- `main`：公开发布与市场主分支；`market-index` 保存公开市场索引。

## 数据适配器插件（`adapters/`）

OntoPlato 内置开放数据源适配器，并通过标准 Java SPI（`io.ontomato.dataengine.dataAdapter.DataAdapterProvider`）加载外部数据适配器插件。本仓库维护以下三款外部数据适配器；厂商 JDBC 驱动不提交进仓库，而是在本地构建时由 Maven 从 Maven Central 自动下载：

| 适配器 | 目标数据库 | 模块路径 | 版本 | 厂商 JDBC 驱动（Maven Central） |
| --- | --- | --- | --- | --- |
| `dm` | 达梦（DM） | `adapters/dm` | `1.2.0` | `com.dameng:DmJdbcDriver18:8.1.3.140` |
| `db2` | IBM DB2 | `adapters/db2` | `1.2.0` | `com.ibm.db2:jcc:11.5.9.0` |
| `oracle` | Oracle Database | `adapters/oracle` | `1.2.0` | `com.oracle.database.jdbc:ojdbc8:21.15.0.0` |

三款适配器都继承宿主共享的 `JdbcDataAdapter` 底座，支持显式结构物化、迁移及批量对象/关系接入；运行宿主须包含对应的 Oracle、达梦或 DB2 JDBC 方言支持。真库契约测试读取 `ONTOMATO_TEST_{ORACLE,DM,DB2}_{URL,USER,PASSWORD}`，未设置时跳过。

## 身份认证插件（`identity/`）

OntoPlato 产品本身仅内置本地账号登录，外部身份认证与目录同步均通过标准 Java SPI（`io.ontomato.dataengine.identity.spi.IdentityPlugin`）以部署目录 JAR 的形态加载：

| 插件 | 默认插件 ID | 模块路径 | 版本 | 能力 | 运行时依赖 |
| --- | --- | --- | --- | --- | --- |
| `ldap` | `standard-ldap` | `identity/ldap` | `1.0.0` | `password` | 无（仅使用 JDK JNDI） |
| `wecom` | `wecom` | `identity/wecom` | `1.0.1` | `redirect`、`directory` | `com.google.code.gson:gson:2.11.0`（已打入离线 `.tar.gz`） |

配置项与 `identity-plugins.yaml` 示例见 [identity/ldap/README.md](identity/ldap/README.md) 与 [identity/wecom/README.zh-CN.md](identity/wecom/README.zh-CN.md)。

> **`wecom` 版本兼容说明：** `wecom` `1.0.1` 要求 OntoPlato 的 `IdentityPlugin.BeginRequest` 包含 `userAgent()`（已在 `OntoPlato` `develop` 及之后切出的发行版中提供；在此之前的旧 `api1` 构建不兼容）。在该改动合入 `OntoPlato` `main` 之前，请使用 `--product-ref develop` 本地构建，并仅在 `main` 已包含该改动后再打 `wecom-v*` 发布标签。

每款插件在各自模块的 `pom.xml` 中独立维护 `<version>`。

## 执行引擎适配器（`engines/`）

OntoPlato 内置 PI 执行引擎，并通过执行引擎插件 SPI（`apiVersion: 1`，在 `payload/adapter.json` 声明元数据，零第三方 npm 依赖的 ESM 工厂入口 `payload/index.mjs`，在会话沙箱内只读挂载至 `/opt/ontoplato-engine`）加载外部执行引擎适配器：

| 引擎 | 官方市场包标识 | 模块路径 | 版本 | 支持架构 | 上游程序 |
| --- | --- | --- | --- | --- | --- |
| `opencode` | `ontoplato:execution-engine-adapter:opencode` | `engines/opencode` | `2.5.1` | `amd64`、`arm64` | OpenCode CLI `v2.5.1`（按 `sources.lock` 装配时下载并校验 SHA-256，不提交进仓库） |

使用 Node.js 24+ 运行离线单测与启动器集成测试：

```bash
node --test engines/opencode/test/*.test.mjs
```

本地装配完整的双架构 `payload/` 目录（可设置 `OPENCODE_CACHE_DIR` 复用本地已校验的发布归档避免重复下载）：

```bash
bash engines/opencode/assemble.sh ./dist/opencode-payload
```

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
tar -xzf ./dist/adapters/ontoplato-adapter-dm-1.1.0-api1.tar.gz -C <部署目录>/backend_data/adapters/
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
unzip -p ontoplato-adapter-dm-1.1.0-api1.jar META-INF/MANIFEST.MF | grep -E 'OntoPlato-Adapter-Api-Version|Implementation-Version'

# 身份插件
unzip -p ontoplato-identity-ldap-1.0.0-api1.jar META-INF/MANIFEST.MF | grep -E 'OntoPlato-Identity-Api-Version|Implementation-Version'
```

2. 查看部署所用 `ontoplato-data-engine` 镜像期望的接口版本号：

```bash
docker inspect --format 'adapter={{ index .Config.Labels "io.ontomato.adapter-api-version" }} identity={{ index .Config.Labels "io.ontomato.identity-api-version" }}' <data-engine镜像>
```

两个整数一致即兼容。如果插件缺少对应清单头或与运行中的后端版本不一致，OntoPlato 会在启动时跳过该插件子目录并打印明确报错原因，不影响其他插件或后端正常启动。

## 公开市场（`market/`）

本仓库同时作为 OntoPlato 的**公开市场来源**。已上架的市场制品发布为不可变的 GitHub Release 附件，目录索引维护在 `market-index` 分支上。

- **公开索引地址**：`https://raw.githubusercontent.com/ontomato-ai/ontoplato-plugins/market-index/index.json`
- **制品基址**：`https://github.com/ontomato-ai/ontoplato-plugins/releases/download/`（每个版本发布在 `market-<key>/package.zip`）

### 公开市场官方插件包

公开市场现已直接提供本仓库全部官方插件的完整可安装包（通过 `market/assemblies.json` 按需装配，含数据适配器厂商 JDBC 驱动、身份插件运行时依赖 JAR 及 `identity-plugins.example.yaml` 配置示例）：

| 包标识 | 类型 | 版本 | 提供的能力 / 标识 |
| --- | --- | --- | --- |
| `ontoplato:data-adapter:dm` | `data-adapter` | `1.1.0` | `dm` |
| `ontoplato:data-adapter:db2` | `data-adapter` | `1.1.0` | `db2` |
| `ontoplato:data-adapter:oracle` | `data-adapter` | `1.1.0` | `oracle` |
| `ontoplato:identity-plugin:standard-ldap` | `identity-plugin` | `1.0.0` | `password` |
| `ontoplato:identity-plugin:wecom` | `identity-plugin` | `1.0.1` | `redirect`、`directory` |
| `ontoplato:execution-engine-adapter:opencode` | `execution-engine-adapter` | `2.5.1` | `opencode` |

### 目录约定

- `market/packages/<任意目录>/`：单个静态市场包版本的源文件目录（建议按 `market/packages/<kind>/<publisher>/<name>/<version>/` 组织），每一类包只保留一种提交形状：
  - **通用应用（`application`）**：目录内**只放 `package.zip`**（即从 OntoPlato 应用广场直接导出的应用包，已内含 `ontoplato-market.json`），**不再另写 `market.json`**。`market-cli stage` 直接读取包内原有统一清单，按本仓来源写入 `sourceLevel: "public"` 并重算 `checksum`。
  - **组件包（`component-package`）**、**技能（`skill`）**、**身份插件（`identity-plugin`）**、**数据适配器（`data-adapter`）**与**执行引擎适配器（`execution-engine-adapter`）**（原生格式不含 `ontoplato-market.json` 的类型）：目录内只放 `market.json`（不填写 `sourceLevel` 和 `checksum`）与原格式载荷 `payload.zip` 或 `payload/`（二者只能选其一，且载荷内不得嵌入 `ontoplato-market.json`）。
- `market/assemblies.json` 与 `market/assemblies/`：按需装配型市场包登记清单与 `market.json` 声明（覆盖含大型上游双架构二进制的执行引擎适配器，以及含厂商 JDBC 驱动或运行时依赖 JAR 的官方 Java 数据适配器与身份认证插件，避免将二进制与第三方 JAR 提交进 git）。`scripts/market.sh` 会先将 `market/packages/` 复制到临时工作目录，并**仅对尚未在 `market-index` 发布的 `id@version`** 执行 `assembleScript` 装配载荷，后续不改该包的 PR 与发布零下载耗时。
- `market/changes.json`：目录级的维护人变更与版本归档清单，由 `market-cli stage` 统一校验并应用。
- `market/product-ref`：市场校验与发布所使用的 OntoPlato 固定产品 ref（完整提交 SHA 或 tag，不得使用分支名）。

`market/` 与 `engines/` 下的全部改动均受 `.github/CODEOWNERS` 与主分支保护规则约束，必须经 PR 校验并审核合入 `main`。包归属按**完整包标识**（`publisher:kind:name`）由人工审核把关，不再限制同一发布者只能在一个来源发布——同一发布者可同时维护公开包 A 和私有包 B，只要同一个完整包标识不在两源同时存在未归档版本且 `id@version` 不撞号即可。

### 上架市场包

当前 `market-cli` 已支持全部 6 类市场成果的原格式校验与发布：`application`、`component-package`、`skill`、`identity-plugin`、`data-adapter` 和 `execution-engine-adapter`。

1. 在 `market/packages/` 下新建静态版本目录（应用放入 `package.zip`，其他类型放入 `market.json` 与 `payload.zip` 或 `payload/`）；或对包含大型上游二进制的包，在 `market/assemblies.json` 中登记坐标、在 `market/assemblies/` 下放置 `market.json` 并在 `engines/` 下提供装配脚本。
2. 向 `main` 提 PR。`CI` 中的 `Validate market packages` 任务（仅持只读权限）会按 `market/product-ref` 调用 `scripts/market.sh validate`（按需装配尚未发布的 `assemblies.json` 条目至临时目录并运行 `market-cli stage`），对照当时的正式公开索引校验待发布包、原格式、`changes.json` 及完整新索引上的依赖，只输出结果，不发布制品。公开 CI 不读取私有仓。
3. 审核合入 `main` 后，当 `market/**`、`engines/**`、`adapters/**`、`identity/**` 或市场/装配脚本有改动时触发 `Publish Market` 工作流并串行执行：
   1. 取上一份正式索引，按需装配 `market/assemblies.json` 中尚未发布的版本，并调用 `market-cli stage` 一次性对仓库里有、正式索引里没有的坐标出包校验，应用 `market/changes.json` 并在完整新索引上规划依赖；
   2. 从已审核的提交创建受保护的 `market-<key>` 标签；
   3. 创建草稿 Release，上传 `package.zip`，再正式发布（受 Release immutability 锁定）；
   4. 匿名回读公开下载地址并运行 `market-cli verify-download`；
   5. 全部成功后，以一次提交将完整新索引推进到 `market-index` 分支。

已发布的版本不可修改或覆盖。请勿修改 `market/packages/` 下已上架的版本目录或 `market/assemblies.json` 中已发布的条目；发布新版本请另建新目录或新条目。

如果 `Publish Market` 在推进 `market-index` 前失败，直接在 GitHub Actions 页面重跑该次失败的工作流即可补发；后续任意涉及 `market/**` 或 `engines/**` 的主分支推送也会因为“仓库里有、正式索引里没有”自动补上尚未进入索引的坐标。

### 同一个包标识从私有转到公开

包归属按完整标识审核且公开 CI 不读私有仓，因此将已在私有来源发布过的包标识转到公开来源时，按以下步骤经两仓审核完成：

1. **停止私有来源新发**：暂停在私有仓继续发布该完整包标识的新版本。
2. **归档私有历史版本**：在私有仓通过 `market/changes.json` 的 `archive` 将该完整包标识所有未归档版本归档，经审核合入并确认私有索引已更新（历史归档制品仍保留并可供已安装现场取回）。
3. **在公开仓发下一个未用过的版本号**：在本仓提 PR，沿用原完整包标识并提交**尚未在私有来源发布过的新版本号**；审核人核对私有历史记录，确认旧版已归档且不会出现 `id@version` 撞号后合入。
4. **发布与冲突兜底**：合入 `main` 后由 `Publish Market` 发布公开版本。若同一完整包标识在公私两源仍有未归档版本或 `id@version` 撞号，私有 CI 和工作台选版都会拒绝该包标识。

### 更换维护人与归档版本

更换维护人与归档已发布版本均通过提 PR 修改 `market/changes.json` 完成（由 `market-cli stage` 校验并应用）：

```json
{
  "maintainers": [
    {
      "id": "acme:application:demo",
      "maintainer": {
        "name": "New Maintainer",
        "contact": "https://example.com/contact"
      }
    }
  ],
  "archive": [
    {
      "id": "acme:application:demo",
      "version": "1.0.0"
    }
  ]
}
```

- **更换维护人**：在 `maintainers` 中新增或更新对应包 `id` 的维护人信息。
- **归档版本**：在 `archive` 中追加 `{ "id", "version" }`。归档后原制品与下载地址继续保留，已安装环境仍可取回，仅在默认选版时跳过。

PR 阶段由 CI 对照正式索引校验 `market/changes.json`；合入 `main` 后由 `Publish Market` 更新 `market-index`。

## 版本管理与 CI / Release

- **CI**：每次向 `main`、`develop`、`release/5.0`、`release/4.x` 推送或提交 PR 时构建并运行全部插件测试。`release/5.0` 对接 `ontomato-ai/OntoPlato` 的 `release/5.0`，其余分支与 PR 对接 `develop`，产品接口一有破坏性改动就能发现。CI 同时运行执行引擎适配器的离线单测（`node --test engines/opencode/test/*.test.mjs`）；PR 还运行 `Validate market packages`（只读权限），按 `market/product-ref` 调用 `scripts/market.sh validate` 校验市场包与目录变更。
- **市场发布**：当向 `main` 的推送改动了 `market/**`、`engines/**`、`adapters/**`、`identity/**` 或市场/装配脚本时触发 `Publish Market` 工作流（通过 `concurrency` 串行执行，持有 `contents: write`），按需装配并发布尚未进入正式索引的市场包，并将 `market/changes.json` 应用到 `market-index`。
- **Java 插件 Release**：推送 `<插件名>-v<版本>` 标签（例如 `dm-v1.1.0` 或 `ldap-v1.0.0`，须与对应模块 `pom.xml` 中的 `<version>` 一致）时，自动对着 OntoPlato `main` 构建测试并发布 GitHub Release；适配器附件仅放插件 JAR（不附带厂商驱动），身份插件附带插件 JAR 与离线压缩包。

## 开源协议

本仓库采用标准 [Apache License 2.0](LICENSE) 开源协议。本地构建时从 Maven Central 下载的第三方厂商 JDBC 驱动遵循各自厂商的许可协议；包装配阶段下载的第三方执行引擎程序（如 OpenCode CLI 及其内嵌组件）遵循各自上游许可协议，并随装配包附带完整许可证原文与 `THIRD-PARTY-NOTICES.txt`。
