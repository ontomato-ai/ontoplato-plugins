# OntoPlato WeCom (Enterprise WeChat) Self-Built App Identity Plugin

[简体中文](README.zh-CN.md)

Official Java SPI identity plugin (`io.ontomato.dataengine.identity.spi.IdentityPlugin`) for integrating OntoPlato with a **WeCom self-built application (企业微信自建应用)**:

- **Redirect SSO (`redirect`)**:
  - System browsers redirect to WeCom's new Web Login (`login.work.weixin.qq.com/wwlogin/sso/login`, supporting QR code scan and WeCom desktop client quick sign-in).
  - WeCom's embedded WebView (detected automatically via `wxwork` in `User-Agent`) branches to OAuth2 silent authorization (`open.weixin.qq.com/connect/oauth2/authorize?scope=snsapi_base`), enabling one-tap entry from the WeCom Workbench app homepage.
  - Both entry points enforce the same admission boundary: after exchanging `code` via `auth/getuserinfo`, the plugin checks `user/get` so only active/unactivated enterprise members within the self-built app's visible range can sign in.
- **Department & member directory synchronization (`directory`)**:
  - Reads the app visible scope (`agent/get`), visible department tree (`department/list`), and per-department members (`user/list`) using the self-built app's own `corpid`, `agentid`, and `secret`—no Contacts Sync Secret is required, and no sensitive fields (`mobile`, `email`, etc.) are depended on.
  - Syncs departments and member assignments only (does not declare roles, permission policies, or row-permission attributes).
  - Disabled (`status=2`) and departed (`status=5`) members are excluded from the snapshot; unactivated (`status=4`) members are included.
  - Works with OntoPlato's full-snapshot directory reconciliation: managed organizations and members absent from the snapshot are cleaned up according to platform policy (`allowDomainMembershipRevoke: true` is required to revoke domain access for absent members).

## Prerequisites in WeCom Admin Console

1. **Create or select a self-built app** (*App Management → Self-Built Apps*):
   - Record **CorpID** (`corpId`, from *My Company*), **AgentId** (`agentId`), and **Secret** (`secret`).
   - Set the app's **Visible Range (可见范围)** so every active member belongs to at least one **visible department** (for example the root company department or specific target sub-departments). During directory sync, the plugin inspects `agent/get` (and `tag/get` if tags are configured): if any active member is authorized only individually or via a tag without belonging to any visible department returned by `department/list`, sync fails fast rather than silently omitting them or revoking them on subsequent runs.
2. **Configure Enterprise Trusted IP (企业可信 IP)**:
   - Add the outbound public IP address(es) of the host running OntoPlato's `data-engine` container (for example `198.51.100.10`) in the self-built app's *Enterprise Trusted IP* list; otherwise WeCom returns `errcode=60020`.
3. **Configure Authorized Callback Domains**:
   - **WeCom Authorized Login (企业微信授权登录 → Web 网页)**: set the callback domain to your OntoPlato site host (for example `platform.example.com`, or `platform.example.com:8443` if non-standard port).
   - **Web Authorization & JS-SDK (网页授权及 JS-SDK → 可信域名)**: set the same site host for in-app WebView OAuth2.
4. **Host the Domain Ownership Verification File (`WW_verify_*.txt`)**:
   WeCom verifies domain ownership by fetching `https://<your-host>/WW_verify_<token>.txt` at the **site root** (even when OntoPlato is mounted under a `PUBLIC_BASE_PATH`).
   - **When OntoPlato's built-in `gateway` serves the domain directly**:
     1. Place the downloaded `WW_verify_<token>.txt` file in `<deploy-dir>/gateway_verify/`.
     2. Add a read-only bind mount for `gateway` in `<deploy-dir>/docker-compose.override.yml`:
        ```yaml
        services:
          gateway:
            volumes:
              - ./gateway_verify:/etc/nginx/site-verify:ro
        ```
     3. Recreate `gateway` (`docker compose up -d --force-recreate gateway`) and verify `curl -i https://platform.example.com/WW_verify_<token>.txt` returns `200 OK` (`text/plain`).
   - **When an outer reverse proxy / Ingress terminates HTTPS in front of OntoPlato**:
     Serve `WW_verify_<token>.txt` directly at the outer proxy root, or forward `GET /WW_verify_*.txt` to OntoPlato's `gateway`.
5. **(Optional) Configure Workbench App Homepage URL**:
   To let employees open OntoPlato directly from the WeCom Workbench with silent sign-in, set the self-built app's **App Homepage (应用主页)** to:
   - Without `PUBLIC_BASE_PATH`:
     ```text
     https://platform.example.com/api/data-query/sso/identity-plugins/wecom/login
     ```
   - With `PUBLIC_BASE_PATH=/ontoplato`:
     ```text
     https://platform.example.com/ontoplato/api/data-query/sso/identity-plugins/wecom/login
     ```
   (You may append `?redirect=/#/workspace` or another site-relative return path.)

## Installation

> **Always install from the offline `.tar.gz` archive.** Unlike `standard-ldap`, this plugin ships with Gson runtime dependency JARs inside `wecom/`; copying only the bare plugin JAR without its dependency JARs will fail at startup.

1. Build locally or download `ontoplato-identity-wecom-1.0.0-api1.tar.gz` from [Releases](https://github.com/ontomato-ai/ontoplato-plugins/releases), then extract it into `<deploy-dir>/backend_data/identity-plugins/`:

   ```bash
   mkdir -p <deploy-dir>/backend_data/identity-plugins
   tar -xzf ontoplato-identity-wecom-1.0.0-api1.tar.gz -C <deploy-dir>/backend_data/identity-plugins/
   ```

   This creates `<deploy-dir>/backend_data/identity-plugins/wecom/` containing `ontoplato-identity-wecom-1.0.0-api1.jar` and its runtime dependency JARs.

2. Add credentials and public origin to `<deploy-dir>/.env`:

   ```dotenv
   ONTOMATO_IDENTITY_PLUGINS_CONFIG=/deploy/identity-plugins.yaml
   ONTOMATO_PUBLIC_ORIGIN=https://platform.example.com
   WECOM_APP_SECRET=replace-with-your-self-built-app-secret
   ```

3. Register `wecom` in `<deploy-dir>/backend_data/identity-plugins.yaml`:

   ```yaml
   plugins:
     - id: wecom
       enabled: true
       order: 10
       allowedCapabilities: [redirect, directory]
       authPolicy:
         autoProvision: true
         provisionDomainIds: ["<target-domain-id>"]
         provisionRoleNames: ["user"]
         allowedDomains: ["<target-domain-id>"]
       directoryPolicy:
         cron: "0 0 2 * * *"
         targetDomainIds: ["<target-domain-id>"]
         allowGlobalAccountDelete: false
         # Must be true for absencePolicy: revoke_domain to remove absent members from the target domain.
         allowDomainMembershipRevoke: true
       timeoutsMs:
         create: 5000
         beginLogin: 5000
         # Cold token fetch + auth/getuserinfo + user/get (with optional single token refresh)
         completeLogin: 15000
         # Per-department user/list calls scale with visible department count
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

4. Recreate `data-engine` so `.env` changes take effect:

   ```bash
   cd <deploy-dir> && docker compose up -d --force-recreate data-engine
   ```

5. Sign in as `superAdmin`, open **Super Admin Console → Identity Plugins**, confirm `wecom` is `READY`, and run **Preview Sync** before the first **Sync Now** to inspect `organizationsCreated`, `organizationsDeleted`, and member changes.

## Important Operational Notes

- **Platform compatibility**: `wecom` `1.0.0` requires an OntoPlato build whose `IdentityPlugin.BeginRequest` includes `userAgent()` (available on `OntoPlato` `develop` and releases cut after that change; older `api1` builds before `BeginRequest.userAgent()` are not binary-compatible).
- **Global account matching & `loginCodeCase`**: WeCom treats `userid` case-insensitively and does not guarantee identical casing across `user/get` and `user/list`, whereas OntoPlato matches `loginCode` **case-sensitively and globally** across local accounts, LDAP, and all identity plugins (`corpId` and `domainHint` do not isolate accounts). Accounts sharing the same `loginCode` across sources must represent the same person. The default `loginCodeCase: lower` canonicalizes both SSO and directory sync to lowercase so both paths always emit the same identity key. If you are binding to pre-existing mixed-case local OntoPlato accounts, either standardize those local `loginCode` values to lowercase or explicitly set `loginCodeCase: preserve` after confirming WeCom returns consistent casing—avoid changing `loginCodeCase` after accounts have already been provisioned.
- **Duplicate mapped department paths & fail-fast errors**: If two visible WeCom departments map to the same OntoPlato organization path (for example two sibling departments with identical trimmed names, or two same-named departments whose invisible parent departments caused both to be hoisted to the same level), or if an active visible member has no visible department, directory sync fails fast before writing any local changes. Note that OntoPlato sanitizes plugin exception messages in API/UI sync reports (`PLUGIN_CALL_FAILED` with exception class name only) to avoid leaking upstream details—verify department names and app visible-range settings in the WeCom Admin Console if sync fails with `IllegalStateException`.
- **Company root direct members**: When `includeRootDepartment: false` and `rootOrgPath: []`, members assigned directly to WeCom's root department (`parentid=0`) are placed directly in the target OntoPlato domain root organization.
- **Full-snapshot organization deletion**: Any managed organization below the configured scope anchor (`rootOrgPath`, or domain root when `rootOrgPath: []`) that disappears from WeCom's visible department tree is cascade-deleted on sync along with its memberships (including locked ones), positions, organization grants, and external shared-scope references. Always review **Preview Sync** when changing the app's visible range.
- **HTTPS transport requirement**: Custom `apiBaseUrl`, `webLoginBaseUrl`, and `oauthBaseUrl` values must use `https://` for any non-loopback host (`http://` is permitted only for local `localhost` / `127.0.0.1` / `[::1]` testing).

## Settings Reference

| Key | Required | Default | Description |
| --- | --- | --- | --- |
| `corpId` | Yes | — | WeCom Enterprise ID (`corpid`) |
| `agentId` | Yes | — | WeCom self-built app ID (`agentid`, positive integer) |
| `secret` | Yes | — | WeCom self-built app secret (use `"${WECOM_APP_SECRET}"` from `.env`) |
| `apiBaseUrl` | No | `https://qyapi.weixin.qq.com` | WeCom API base URL (`https://` required for non-loopback hosts; override for private WeCom deployments) |
| `webLoginBaseUrl` | No | `https://login.work.weixin.qq.com` | Base URL for WeCom new Web Login (`https://` required for non-loopback hosts) |
| `oauthBaseUrl` | No | `https://open.weixin.qq.com` | Base URL for WeCom embedded WebView OAuth2 (`https://` required for non-loopback hosts) |
| `connectTimeoutMs` | No | `3000` | HTTP connect timeout in milliseconds |
| `readTimeoutMs` | No | `5000` | Single HTTP request timeout in milliseconds |
| `loginCodeCase` | No | `lower` | `lower` (recommended default; lowercase canonicalization) or `preserve` (keep trimmed WeCom `userid` casing); applied identically to SSO and directory sync |
| `rootOrgPath` | No | `[]` | Optional OntoPlato parent organization path under domain root where WeCom departments are mounted (for example `["WeCom"]`) |
| `includeRootDepartment` | No | `false` | Set `true` to include WeCom's `parentid=0` company root department as an organization level |
| `absencePolicy` | No | `revoke_domain` | `revoke_domain` (requires platform `allowDomainMembershipRevoke: true`) or `ignore` |
| `domainHint` | No | `null` | Optional default OntoPlato domain ID hint returned on redirect login |

## Building from Source

From the `ontoplato-plugins` repository root:

```bash
bash scripts/build-plugin.sh wecom --product-ref develop --out ./dist/identity
```
