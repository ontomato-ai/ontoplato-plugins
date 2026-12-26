# OntoPlato Plugins

[简体中文](README.zh-CN.md)

Official external plugins for [OntoPlato](https://github.com/ontomato-ai/OntoPlato).

Plugins are loaded by OntoPlato at startup from isolated subdirectories inside the deployment directory, without rebuilding or modifying product container images.

## Branches and Versions

- `develop`: targets OntoPlato `develop`; the three data adapters support Interface reads.
- `release/5.0`: targets OntoPlato `release/5.0` and stays aligned with `develop`; the three data adapters also support Interface reads.
- `release/4.x`: preserves the previous adapter contract without Interface declarations or implementations.
- `main`: public release and market mainline; `market-index` stores the public market index.

## Data Adapters (`adapters/`)

OntoPlato ships with built-in open-source data adapters and loads additional adapters via Java SPI (`io.ontomato.dataengine.dataAdapter.DataAdapterProvider`). This repository hosts external data adapters whose vendor JDBC drivers are downloaded from Maven Central at build time rather than committed to the repository:

| Adapter | Database | Module Path | Version | Vendor JDBC Driver (Maven Central) |
| --- | --- | --- | --- | --- |
| `dm` | Dameng (DM) | `adapters/dm` | `1.2.0` | `com.dameng:DmJdbcDriver18:8.1.3.140` |
| `db2` | IBM DB2 | `adapters/db2` | `1.2.0` | `com.ibm.db2:jcc:11.5.9.0` |
| `oracle` | Oracle Database | `adapters/oracle` | `1.2.0` | `com.oracle.database.jdbc:ojdbc8:21.15.0.0` |

All three adapters extend the host's shared `JdbcDataAdapter` base for explicit schema materialization, migrations, and batch object/relationship ingestion. They require an OntoPlato host containing the corresponding Oracle, Dameng, or DB2 JDBC dialect support. Real-database contract tests use `ONTOMATO_TEST_{ORACLE,DM,DB2}_{URL,USER,PASSWORD}` and remain skipped when those variables are unset.

## Identity Plugins (`identity/`)

OntoPlato provides local authentication built-in and loads external authentication and directory sync providers via Java SPI (`io.ontomato.dataengine.identity.spi.IdentityPlugin`):

| Plugin | Default Plugin ID | Module Path | Version | Capabilities | Runtime Dependencies |
| --- | --- | --- | --- | --- | --- |
| `ldap` | `standard-ldap` | `identity/ldap` | `1.0.0` | `password` | None (JDK JNDI) |
| `wecom` | `wecom` | `identity/wecom` | `1.0.1` | `redirect`, `directory` | `com.google.code.gson:gson:2.11.0` (bundled in offline `.tar.gz`) |

See [identity/ldap/README.md](identity/ldap/README.md) and [identity/wecom/README.md](identity/wecom/README.md) for settings and `identity-plugins.yaml` examples.

> **Compatibility note for `wecom`:** `wecom` `1.0.1` requires an OntoPlato build whose `IdentityPlugin.BeginRequest` includes `userAgent()` (available on `OntoPlato` `develop` and releases cut after that change; older `api1` builds before `BeginRequest.userAgent()` are not compatible). When building from source before a release lands on `main`, pass `--product-ref develop`.

Each plugin maintains its own independent `<version>` in its module `pom.xml`.

## Execution Engine Adapters (`engines/`)

OntoPlato ships with PI built-in and loads external execution engine adapters through the Execution Engine Plugin SPI (`apiVersion: 1`, declared in `payload/adapter.json` with a zero-dependency ESM factory at `payload/index.mjs`, mounted read-only at `/opt/ontoplato-engine` inside session sandboxes):

| Engine | Official Market Package ID | Module Path | Version | Architectures | Upstream Runtime |
| --- | --- | --- | --- | --- | --- |
| `opencode` | `ontoplato:execution-engine-adapter:opencode` | `engines/opencode` | `2.5.1` | `amd64`, `arm64` | OpenCode CLI `v2.5.1` (downloaded & SHA-256 verified from `sources.lock` at assembly time; never committed to git) |

Run the offline unit and launcher integration tests with Node.js 24+:

```bash
node --test engines/opencode/test/*.test.mjs
```

Assemble a complete dual-arch `payload/` directory locally (set `OPENCODE_CACHE_DIR` to reuse pre-downloaded verified release tarballs):

```bash
bash engines/opencode/assemble.sh ./dist/opencode-payload
```

## Building from Source

Prerequisites: Java 21+, Git, Python 3, and network access to GitHub and Maven Central.

`scripts/build-plugin.sh` shallow-fetches the target [OntoPlato](https://github.com/ontomato-ai/OntoPlato) ref (`--product-ref`), installs `io.ontomato:data-engine-core` locally, runs unit tests, and builds architecture-independent plugin bundles (valid for both `amd64` and `arm64`):

```bash
# Build all adapters and identity plugins against OntoPlato main
bash scripts/build-plugin.sh all --product-ref main --out ./dist

# Build only the standard LDAP or WeCom identity plugin
bash scripts/build-plugin.sh ldap --product-ref main --out ./dist/identity
bash scripts/build-plugin.sh wecom --product-ref develop --out ./dist/identity

# Build only the Dameng (dm) adapter against a specific OntoPlato tag
bash scripts/build-plugin.sh dm --product-ref v5.0.0-preview.5 --out ./dist/adapters

# Build an external plugin directory (for example a private or customer plugin)
bash scripts/build-plugin.sh /path/to/custom-plugin --product-ref main --out ./dist/identity

# Run unit tests only without staging output directories or archives
bash scripts/build-plugin.sh all --product-ref main --test-only
```

For each built plugin, the script produces:

- `<out>/<plugin-id>/` — ready-to-deploy plugin subdirectory containing:
  - `<artifactId>-<version>-api<N>.jar` (Java SPI registration + `OntoPlato-Adapter-Api-Version` or `OntoPlato-Identity-Api-Version` manifest header)
  - Any runtime dependency JARs copied as separate JARs (for example vendor JDBC drivers for adapters; none for `ldap`)
- `<out>/<artifactId>-<version>-api<N>.tar.gz` — offline archive extracting directly to `<plugin-id>/`

When building `all`, adapters are staged under `<out>/adapters/` and identity plugins under `<out>/identity/`.

## Installing into a Deployment

Each plugin must live in its own subdirectory under `<deploy-dir>/backend_data/adapters/` (for data adapters) or `<deploy-dir>/backend_data/identity-plugins/` (for identity plugins). Loose JARs placed directly in the parent directory are ignored.

### Data Adapters

#### Option A: From a local offline build (includes vendor JDBC driver)

```bash
mkdir -p <deploy-dir>/backend_data/adapters
tar -xzf ./dist/adapters/ontoplato-adapter-dm-1.1.0-api1.tar.gz -C <deploy-dir>/backend_data/adapters/
cd <deploy-dir> && docker compose restart data-engine
```

#### Option B: From a GitHub Release

GitHub Release assets for data adapters contain **only the adapter plugin JAR** (vendor JDBC drivers are not redistributed in Releases):

1. Download `ontoplato-adapter-<name>-<version>-api<N>.jar` from [Releases](https://github.com/ontomato-ai/ontoplato-plugins/releases).
2. Download the matching vendor JDBC driver JAR (see the table above) from Maven Central or the database vendor.
3. Place both JARs in `<deploy-dir>/backend_data/adapters/<name>/` and restart `data-engine`.

### Identity Plugins (`standard-ldap`, `wecom`)

1. Extract the offline archive (from local build or GitHub Release) into `backend_data/identity-plugins/` (always use the `.tar.gz` archive for plugins with runtime dependencies such as `wecom`):

```bash
mkdir -p <deploy-dir>/backend_data/identity-plugins
tar -xzf ./dist/identity/ontoplato-identity-ldap-1.0.0-api1.tar.gz -C <deploy-dir>/backend_data/identity-plugins/
# Or for WeCom:
tar -xzf ./dist/identity/ontoplato-identity-wecom-1.0.1-api1.tar.gz -C <deploy-dir>/backend_data/identity-plugins/
```

2. Register the plugin in `<deploy-dir>/backend_data/identity-plugins.yaml` (see [identity/ldap/README.md](identity/ldap/README.md) or [identity/wecom/README.md](identity/wecom/README.md)), put credentials in `<deploy-dir>/.env`, and ensure `ONTOMATO_IDENTITY_PLUGINS_CONFIG=/deploy/identity-plugins.yaml` is set.
3. Recreate or restart the data engine (`docker compose up -d --force-recreate data-engine` after `.env` changes, or `docker compose restart data-engine` for YAML/JAR changes).

### Uninstalling

Remove the plugin subdirectory under `backend_data/adapters/<name>/` or `backend_data/identity-plugins/<id>/` (and its entry in `identity-plugins.yaml` if applicable), then restart `data-engine`.

## Checking API Version Compatibility

Plugins are matched by integer **plugin API version** (`DataAdapterPluginApi.VERSION` or `IdentityPluginApi.VERSION`, both currently `1`), not by OntoPlato patch versions. As long as the API version is unchanged, an already-built plugin continues to work across OntoPlato upgrades without rebuilding.

1. Check the API version declared by a plugin JAR:

```bash
# Data adapter
unzip -p ontoplato-adapter-dm-1.1.0-api1.jar META-INF/MANIFEST.MF | grep -E 'OntoPlato-Adapter-Api-Version|Implementation-Version'

# Identity plugin
unzip -p ontoplato-identity-ldap-1.0.0-api1.jar META-INF/MANIFEST.MF | grep -E 'OntoPlato-Identity-Api-Version|Implementation-Version'
```

2. Check the API versions expected by your `ontoplato-data-engine` image:

```bash
docker inspect --format 'adapter={{ index .Config.Labels "io.ontomato.adapter-api-version" }} identity={{ index .Config.Labels "io.ontomato.identity-api-version" }}' <data-engine-image>
```

The integer values must match. If a plugin's required manifest header is missing or does not match the running engine, OntoPlato skips only that plugin subdirectory, logs the exact mismatch at startup, and continues starting normally.

## Public Market (`market/`)

This repository also serves as the **public market source** for OntoPlato. Published market packages are stored as immutable GitHub Release assets and indexed on the `market-index` branch.

- **Public index**: `https://raw.githubusercontent.com/ontomato-ai/ontoplato-plugins/market-index/index.json`
- **Artifact base URL**: `https://github.com/ontomato-ai/ontoplato-plugins/releases/download/` (each version is published at `market-<key>/package.zip`)

### Official Market Packages

The public market currently publishes ready-to-install packages for all official plugins in this repository (assembled on demand via `market/assemblies.json`, including vendor JDBC drivers, runtime dependency JARs, and identity plugin `identity-plugins.example.yaml` templates):

| Package ID | Kind | Version | Provides |
| --- | --- | --- | --- |
| `ontoplato:data-adapter:dm` | `data-adapter` | `1.1.0` | `dm` |
| `ontoplato:data-adapter:db2` | `data-adapter` | `1.1.0` | `db2` |
| `ontoplato:data-adapter:oracle` | `data-adapter` | `1.1.0` | `oracle` |
| `ontoplato:identity-plugin:standard-ldap` | `identity-plugin` | `1.0.0` | `password` |
| `ontoplato:identity-plugin:wecom` | `identity-plugin` | `1.0.1` | `redirect`, `directory` |
| `ontoplato:execution-engine-adapter:opencode` | `execution-engine-adapter` | `2.5.1` | `opencode` |

### Directory Layout

- `market/packages/<directory>/` — Source directory for one static package version (recommended: `market/packages/<kind>/<publisher>/<name>/<version>/`). Each kind uses strictly one submission shape:
  - **`application`**: Put **only `package.zip`** (the ZIP exported directly from OntoPlato Application Gallery, which already contains `ontoplato-market.json`). Do **not** add a separate `market.json`. `market-cli stage` reads the original unified manifest inside `package.zip`, stamps `sourceLevel: "public"`, and recomputes `checksum`.
  - **`component-package`**, **`skill`**, **`identity-plugin`**, **`data-adapter`**, and **`execution-engine-adapter`** (kinds whose native format does not embed `ontoplato-market.json`): Put **only `market.json`** (without `sourceLevel` or `checksum`) and either **`payload.zip`** or **`payload/`** (never both, and the payload must not embed `ontoplato-market.json`).
- `market/assemblies.json` and `market/assemblies/` — Registry and `market.json` declarations for packages whose runtime artifacts (such as dual-arch execution engine adapters and official Java data adapters / identity plugins with vendor JDBC drivers or runtime JARs) are assembled on demand during staging rather than committed to git. `scripts/market.sh` copies `market/packages/` into a temporary staging tree and runs each entry's `assembleScript` **only when `id@version` is not yet published** in `market-index`, keeping subsequent PRs and publishes zero-overhead.
- `market/changes.json` — Catalog-level maintainer updates and version archival entries applied by `market-cli stage`.
- `market/product-ref` — Pinned OntoPlato full commit SHA or tag (never a branch name) used by CI to run `market-cli`.

All paths under `market/` and `engines/` are protected by `.github/CODEOWNERS` and must be merged into `main` through a reviewed pull request. Package ownership is governed per **full package ID** (`publisher:kind:name`) through repository review; the same publisher may maintain public and private packages concurrently as long as a single full package ID does not have unarchived versions in both sources and `id@version` never collides.

### Publishing a Package

All six market kinds are supported: `application`, `component-package`, `skill`, `identity-plugin`, `data-adapter`, and `execution-engine-adapter`.

1. Add a new static directory under `market/packages/` (for example `market/packages/application/<publisher>/<name>/<version>/` containing only `package.zip`, or `market/packages/component-package/<publisher>/<name>/<version>/` containing only `market.json` and `payload.zip` / `payload/`), or register an assembled package version in `market/assemblies.json` with its `market.json` under `market/assemblies/` and an assembly script under `engines/`.
2. Open a pull request to `main`. The `Validate market packages` job in `CI` runs `scripts/market.sh validate` (assembling any unpublished entries in `market/assemblies.json` into a temporary directory and invoking `market-cli stage` against the current official public index to validate packages, original formats, `changes.json`, and dependencies across the complete candidate index) without publishing anything. Public CI does not read the private repository.
3. After review and merge to `main`, the `Publish Market` workflow triggers when `market/**`, `engines/**`, `adapters/**`, `identity/**`, or the market/assembly scripts change and runs serially:
   1. Fetches the previous official index, assembles any unpublished entries in `market/assemblies.json`, and runs `market-cli stage` to pack and verify all coordinates not yet in the index, apply `market/changes.json`, and validate dependencies on the complete candidate index.
   2. Creates the protected `market-<key>` tag from the reviewed commit on `main`.
   3. Creates a draft GitHub Release, uploads `package.zip`, and publishes the immutable Release.
   4. Downloads the published asset anonymously and verifies it with `market-cli verify-download`.
   5. Advances `market-index` with the complete new `index.json` in a single commit.

Published versions are immutable. Never edit a previously published package directory under `market/packages/` or previously published entry in `market/assemblies.json`; publish a new version in a new directory instead.

If `Publish Market` fails before advancing `market-index`, re-run the failed workflow run directly to resume publishing. Any subsequent push to `main` touching `market/**` or `engines/**` also automatically picks up coordinates present under `market/packages/` or `market/assemblies.json` that are not yet recorded in the official `index.json`.

### Transferring a Package ID from Private to Public

Because source ownership is per full package ID and public CI does not read the private repository, transferring an existing private package ID to the public source is coordinated through review in both repositories:

1. **Stop private releases**: Stop submitting new versions of that full package ID in the private repository.
2. **Archive prior private versions**: In the private repository, add every unarchived version of that ID to `market/changes.json` (`archive`), merge after review, and confirm the private index is updated. Historical archived artifacts stay downloadable for existing deployments.
3. **Publish the next unused version here**: Open a PR in this repository with the same full package ID and a **new, unused version** (never reuse any version previously published privately). Reviewers verify the private history so `id@version` does not collide and prior private versions are archived before merging.
4. **Verify**: Once merged, `Publish Market` publishes the new public version. If any full ID still has unarchived versions in both sources or collides on `id@version`, both private CI and the Workbench catalog planner reject selecting that ID.

### Changing Maintainer or Archiving a Version

Both operations go through a pull request editing `market/changes.json` (applied by `market-cli stage`):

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

- **Change maintainer**: Add or update the package's entry in `maintainers`.
- **Archive a version**: Add `{ "id", "version" }` to `archive`. Archived versions remain downloadable at their original URLs for existing environments, but are skipped during default version selection.

PR CI validates `market/changes.json` against the current official index; merging to `main` triggers `Publish Market` to update `market-index`.

## Releases and CI

- **CI**: Every push to `main`, `develop`, `release/5.0`, or `release/4.x`, and every pull request, builds and tests all plugins. `release/5.0` targets `ontomato-ai/OntoPlato` `release/5.0`; the other branches and pull requests target `develop`, catching SPI changes early. CI also runs execution engine adapter unit tests (`node --test engines/opencode/test/*.test.mjs`). Pull requests additionally run `Validate market packages` (read-only permissions) via `scripts/market.sh validate` using the pinned `market/product-ref`.
- **Market publishing**: Pushes to `main` touching `market/**`, `engines/**`, `adapters/**`, `identity/**`, or the market/assembly scripts trigger `Publish Market` (serial via `concurrency`, `contents: write`) to assemble and publish any coordinates in `market/packages/` or `market/assemblies.json` not yet in the official index and apply `market/changes.json` to `market-index`.
- **Java plugin releases**: Pushing a tag named `<plugin>-v<version>` (for example `dm-v1.1.0` or `ldap-v1.0.0`, matching `<version>` in that module's `pom.xml`) builds and tests that plugin against OntoPlato `main` and publishes a GitHub Release. Adapter releases attach only the adapter JAR; identity plugin releases attach the plugin JAR and offline archive.

## License

This repository is licensed under the [Apache License 2.0](LICENSE). Third-party vendor JDBC drivers downloaded from Maven Central during local builds and third-party execution engine binaries downloaded during package assembly (accompanied by their upstream license files and `THIRD-PARTY-NOTICES.txt` in each assembled package) remain subject to their respective upstream licenses.
