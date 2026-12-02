# OntoPlato Standard LDAP Identity Plugin

Pure Java (JDK JNDI) password authentication plugin for OntoPlato implementing `io.ontomato.dataengine.identity.spi.IdentityPlugin`, with zero third-party runtime dependencies.

## Features

- Direct DN template bind (`userDn`) and service-account search-then-bind (`searchBase` + `searchFilter` + `bindDn` + `bindPassword`).
- `ldap://` and `ldaps://` with configurable connect/read timeouts and TLS certificate verification toggle (`tlsRejectUnauthorized`).
- RFC 4514 DN escaping and RFC 4515 filter escaping before interpolation.
- Strict unique-match enforcement in search mode and configurable display name / email attribute mapping.

## Configuration (`backend_data/identity-plugins.yaml`)

Install the plugin JAR into `<deploy-dir>/backend_data/identity-plugins/standard-ldap/` and register it in `backend_data/identity-plugins.yaml`. Store credentials in the deployment `.env` and reference them with `${ENV_VAR}`.

### Search-then-bind mode

```yaml
plugins:
  - id: standard-ldap
    enabled: true
    order: 10
    allowedCapabilities: [password]
    authPolicy:
      autoProvision: false
      provisionDomainIds: []
      provisionRoleNames: []
      allowedDomains: []
    timeoutsMs:
      create: 5000
      password: 5000
    settings:
      url: ldaps://directory.example.com:636
      searchBase: dc=example,dc=com
      searchFilter: "(uid=${username})"
      bindDn: uid=reader,ou=service,dc=example,dc=com
      bindPassword: "${LDAP_BIND_PASSWORD}"
      displayNameAttr: cn
      emailAttr: mail
      connectTimeoutMs: 5000
      readTimeoutMs: 5000
      tlsRejectUnauthorized: true
```

### Direct DN template mode

```yaml
plugins:
  - id: standard-ldap
    enabled: true
    order: 10
    allowedCapabilities: [password]
    timeoutsMs:
      create: 5000
      password: 5000
    settings:
      url: ldaps://directory.example.com:636
      userDn: "uid=${username},ou=users,dc=example,dc=com"
      timeoutMs: 5000
      tlsRejectUnauthorized: true
```

## Settings Reference

| Key | Required | Default | Description |
| --- | --- | --- | --- |
| `url` | Yes | — | LDAP server URL (`ldap://...` or `ldaps://...`) |
| `userDn` | Direct mode | — | DN template containing `${username}` |
| `searchBase` | Search mode | — | Base DN for subtree search |
| `searchFilter` | Search mode | — | LDAP filter containing `${username}` (for example `(uid=${username})`) |
| `bindDn` | Search mode | — | Service account DN used to search user entries |
| `bindPassword` | Search mode | — | Service account password (use `"${LDAP_BIND_PASSWORD}"` from `.env`) |
| `displayNameAttr` | No | `cn` | Attribute mapped to `userName` in search mode |
| `emailAttr` | No | `mail` | Attribute mapped to `email` in search mode |
| `timeoutMs` | No | `5000` | Default connect and read timeout in milliseconds |
| `connectTimeoutMs` | No | `timeoutMs` | TCP/TLS connect timeout in milliseconds |
| `readTimeoutMs` | No | `timeoutMs` | LDAP read/search timeout in milliseconds |
| `tlsRejectUnauthorized` | No | `true` | Set to `false` to skip certificate and hostname verification for self-signed LDAPS |

## Building

From the repository root:

```bash
bash scripts/build-plugin.sh ldap --product-ref main --out ./dist/identity
```
