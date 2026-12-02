# OntoPlato 企业微信自建应用身份插件

[English](README.md)

基于标准 Java SPI（`io.ontomato.dataengine.identity.spi.IdentityPlugin`）实现的通用**企业微信自建应用**身份插件，不改产品业务代码、不出定制镜像，一次性接通单点登录与组织成员同步：

- **跳转单点登录（`redirect`）**：
  - 系统浏览器自动跳转企业微信新版 Web 登录（`login.work.weixin.qq.com/wwlogin/sso/login`，同时支持扫码与企业微信桌面端快登）。
  - 企业微信客户端内置 WebView（按 `User-Agent` 含 `wxwork` 自动识别）自动分流至 OAuth2 静默授权（`open.weixin.qq.com/connect/oauth2/authorize?scope=snsapi_base`），支持工作台应用主页一点即进。
  - 两条登录入口采用同一准入边界：用 `code` 调 `auth/getuserinfo` 换取企业成员 `userid` 后，再通过 `user/get` 核验该成员属于本自建应用可见范围且非禁用/离职状态。
- **组织与成员全量同步（`directory`）**：
  - 仅使用自建应用凭证（`corpid`、`agentid`、`secret`）调用 `agent/get`、`department/list` 与逐部门 `user/list`，不依赖“通讯录同步 Secret”，也不依赖手机、邮箱等敏感字段。
  - 仅同步部门树与成员归属（不申报角色、权限策略或行权限属性）。
  - 自动排除企业微信中已禁用（`status=2`）与已退出企业（`status=5`）成员，保留未激活（`status=4`）新成员。
  - 与 OntoPlato 全量快照对账引擎协同：快照中消失的受管组织会在单事务内自底向上级联清理；若需对缺席成员自动撤销目标域资格，须在平台策略中显式开启 `allowDomainMembershipRevoke: true`。

## 企业微信管理后台前置配置

1. **创建或选择自建应用**（*应用管理 → 自建应用*）：
   - 记录 **企业 ID**（`corpId`，位于*我的企业*）、应用 **AgentId**（`agentId`）与 **Secret**（`secret`）。
   - 配置自建应用的**可见范围**，确保所有在职可见成员均归属于至少一个**可见部门**（例如根部门或指定目标子部门）。目录同步会同时核对 `agent/get`（以及已配置标签时的 `tag/get`）：若存在仅按个人或标签授权、但所属部门不在 `department/list` 内的在职成员，同步会在读取边界直接快速失败，避免静默漏人或把已同步成员误判缺席。
2. **配置企业可信 IP**：
   - 将运行 OntoPlato `data-engine` 容器的宿主机出口公网 IP（例如 `198.51.100.10`）加入自建应用的*企业可信 IP*；未配置时企业微信接口会返回 `errcode=60020`。
3. **配置授权回调域**：
   - **企业微信授权登录 → Web 网页**：填写 OntoPlato 对外域名（例如 `platform.example.com`，若使用非默认端口需带端口）。
   - **网页授权及 JS-SDK → 可信域名**：填写同一对外域名，用于企业微信客户端内置 WebView 静默授权。
4. **挂载可信域名校验文件（`WW_verify_*.txt`）**：
   企业微信在校验可信域名时会向站点根路径请求 `https://<你的域名>/WW_verify_<token>.txt`（即使 OntoPlato 配置了 `PUBLIC_BASE_PATH` 子路径，企微仍请求站点根）。
   - **OntoPlato 自带 `gateway` 直接对外服务时**：
     1. 将从企微后台下载的 `WW_verify_<token>.txt` 放到 `<部署目录>/gateway_verify/`；
     2. 在 `<部署目录>/docker-compose.override.yml` 中为 `gateway` 添加只读挂载：
        ```yaml
        services:
          gateway:
            volumes:
              - ./gateway_verify:/etc/nginx/site-verify:ro
        ```
     3. 重建 `gateway` 容器（`docker compose up -d --force-recreate gateway`），验证 `curl -i https://platform.example.com/WW_verify_<token>.txt` 返回 `200 OK`（`text/plain`）。
   - **前方已有外层反向代理 / Ingress 终结 HTTPS 时**：
     直接由外层代理在站点根返回 `WW_verify_<token>.txt`，或将 `GET /WW_verify_*.txt` 转发给 OntoPlato 的 `gateway`。
5. **（可选）配置工作台应用主页**：
   如需员工在企业微信手机端或桌面端工作台点击应用图标直接免登进入 OntoPlato，将自建应用**应用主页**设为：
   - 未配置 `PUBLIC_BASE_PATH` 时：
     ```text
     https://platform.example.com/api/data-query/sso/identity-plugins/wecom/login
     ```
   - 配置了 `PUBLIC_BASE_PATH=/ontoplato` 时：
     ```text
     https://platform.example.com/ontoplato/api/data-query/sso/identity-plugins/wecom/login
     ```
   （可按需附加 `?redirect=/#/workspace` 等站内相对跳转路径。）

## 安装与配置

> **请务必通过离线 `.tar.gz` 压缩包安装。** 与无外部依赖的 `standard-ldap` 不同，企微插件依赖 Gson 运行时 JAR（已一并打入压缩包的 `wecom/` 目录）；只放单独的插件主 JAR 会因缺少依赖而启动失败。

1. 本地构建或从 [Releases](https://github.com/ontomato-ai/ontoplato-plugins/releases) 下载 `ontoplato-identity-wecom-1.0.0-api1.tar.gz`，解压到 `<部署目录>/backend_data/identity-plugins/`：

   ```bash
   mkdir -p <部署目录>/backend_data/identity-plugins
   tar -xzf ontoplato-identity-wecom-1.0.0-api1.tar.gz -C <部署目录>/backend_data/identity-plugins/
   ```

   解压后得到 `<部署目录>/backend_data/identity-plugins/wecom/`，内含 `ontoplato-identity-wecom-1.0.0-api1.jar` 及运行时依赖 JAR。

2. 在 `<部署目录>/.env` 中配置插件清单路径、对外来源与自建应用密钥：

   ```dotenv
   ONTOMATO_IDENTITY_PLUGINS_CONFIG=/deploy/identity-plugins.yaml
   ONTOMATO_PUBLIC_ORIGIN=https://platform.example.com
   WECOM_APP_SECRET=replace-with-your-self-built-app-secret
   ```

3. 在 `<部署目录>/backend_data/identity-plugins.yaml` 中登记 `wecom`：

   ```yaml
   plugins:
     - id: wecom
       enabled: true
       order: 10
       allowedCapabilities: [redirect, directory]
       authPolicy:
         autoProvision: true
         provisionDomainIds: ["<目标域ID>"]
         provisionRoleNames: ["user"]
         allowedDomains: ["<目标域ID>"]
       directoryPolicy:
         cron: "0 0 2 * * *"
         targetDomainIds: ["<目标域ID>"]
         allowGlobalAccountDelete: false
         # 必须显式设为 true，absencePolicy: revoke_domain 才会对缺席成员执行撤域
         allowDomainMembershipRevoke: true
       timeoutsMs:
         create: 5000
         beginLogin: 5000
         # 预留冷 token 获取 + auth/getuserinfo + user/get（含单次 token 失效刷新）
         completeLogin: 15000
         # 逐部门拉取 user/list，请按可见部门规模适当调大
         directory: 120000
       settings:
         corpId: "ww0000000000000000"
         agentId: 1000002
         secret: "${WECOM_APP_SECRET}"
         connectTimeoutMs: 3000
         readTimeoutMs: 5000
         loginCodeCase: lower
         rootOrgPath: []
         includeRootDepartment: false
         absencePolicy: revoke_domain
   ```

4. 重建 `data-engine` 容器使 `.env` 生效：

   ```bash
   cd <部署目录> && docker compose up -d --force-recreate data-engine
   ```

5. 以 `superAdmin` 登录，进入**超管控制台 → 身份插件**确认 `wecom` 状态为**就绪**；首次同步前请先点击**预览同步**核对新建组织、删除组织与成员变更计数，确认无误再执行**立即同步**。

## 运维注意事项

- **平台版本兼容性**：`wecom` `1.0.0` 要求 OntoPlato 的 `IdentityPlugin.BeginRequest` 包含 `userAgent()`（已在 `OntoPlato` `develop` 及之后切出的发行版中提供；在此之前的旧 `api1` 构建在二进制上不兼容）。
- **全局账号复用与 `loginCodeCase`**：企业微信内部 `userid` 不区分大小写且不保证 `user/get` 与 `user/list` 返回完全一致的大小写，而 OntoPlato 跨本地账号、LDAP 与全部身份插件按**精确大小写 `loginCode`** 全局匹配同一自然人（`corpId`、`domainHint` 均不会隔离平台账号）。若同时启用多个来源，同名 `loginCode` 必须指向同一人；默认 `loginCodeCase: lower` 会在登录与目录同步两端统一转小写以生成同一身份键。若需对接已存在的混合大小写本地账号，请先将本地 `loginCode` 统一规范为小写，或在确认企微各接口大小写一致后显式配置 `loginCodeCase: preserve`——**已有账号后请勿随意切换该项**。
- **目标路径重名与可见范围校验失败**：若两个可见部门映射到同一 OntoPlato 目标路径（例如同父下 trim 后重名，或不同不可见父部门下的同名子部门被同时提升到同一层），或存在仅按个人/标签授权且无可见部门的在职成员，同步会在快照写入前快速失败，本地数据零改动。注意平台出于安全隔离仅在界面同步报告中展示脱敏后的错误类型（`PLUGIN_CALL_FAILED` 与异常类名），不会透传插件原始异常正文；若遇到 `IllegalStateException` 失败，请核对企微后台的部门名称及应用可见范围。
- **企业根部门直属成员**：当 `includeRootDepartment: false` 且 `rootOrgPath: []` 时，直接挂在企微根部门（`parentid=0`）下的成员会落入 OntoPlato 目标域根组织，并照常纳入缺席撤域判定。
- **全量快照删除受管组织**：受管范围锚点（`rootOrgPath`，为空时即域根组织）之下凡不再出现在企微可见部门树中的组织，同步时会连同其下子组织、成员归属（含已锁定）、岗位与任职、组织授权及外部共享范围引用一并删除；调整企微应用可见范围后请先执行**预览同步**确认影响。
- **HTTPS 传输要求**：覆盖 `apiBaseUrl`、`webLoginBaseUrl`、`oauthBaseUrl` 时，非本机回环地址（非 `localhost` / `127.0.0.1` / `[::1]`）必须使用 `https://`。

## `settings` 参数说明

| 参数 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `corpId` | 是 | — | 企业微信企业 ID（`corpid`） |
| `agentId` | 是 | — | 企业微信自建应用 ID（`agentid`，正整数） |
| `secret` | 是 | — | 企业微信自建应用 Secret（推荐通过 `"${WECOM_APP_SECRET}"` 引用 `.env`） |
| `apiBaseUrl` | 否 | `https://qyapi.weixin.qq.com` | 企微接口根地址（非本机地址须为 `https://`，私有化企微可覆盖） |
| `webLoginBaseUrl` | 否 | `https://login.work.weixin.qq.com` | 企微新版 Web 登录根地址（非本机地址须为 `https://`） |
| `oauthBaseUrl` | 否 | `https://open.weixin.qq.com` | 企微客户端内置 WebView OAuth2 根地址（非本机地址须为 `https://`） |
| `connectTimeoutMs` | 否 | `3000` | 单次 HTTP 连接超时（毫秒） |
| `readTimeoutMs` | 否 | `5000` | 单次 HTTP 读取超时（毫秒） |
| `loginCodeCase` | 否 | `lower` | `lower`（默认，统一转小写）或 `preserve`（原样保留 trim 后的 `userid`），登录与目录同步共用同一规则 |
| `rootOrgPath` | 否 | `[]` | 同步组织在目标域根下的挂载路径（例如 `["企业微信"]`；默认 `[]` 表示整棵域组织树） |
| `includeRootDepartment` | 否 | `false` | 设为 `true` 时保留企微根部门（`parentid=0`）作为一级组织节点 |
| `absencePolicy` | 否 | `revoke_domain` | `revoke_domain`（需平台开启 `allowDomainMembershipRevoke: true`）或 `ignore` |
| `domainHint` | 否 | `null` | 可选的跳转登录默认目标域 ID 提示 |

## 本地构建

在 `ontoplato-plugins` 仓库根目录执行：

```bash
bash scripts/build-plugin.sh wecom --product-ref develop --out ./dist/identity
```
