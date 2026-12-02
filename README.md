# OntoPlato Plugins

[简体中文](README.zh-CN.md)

Official external plugins for [OntoPlato](https://github.com/ontomato-ai/OntoPlato).

Plugins are loaded by OntoPlato at startup from isolated subdirectories inside the deployment directory, without rebuilding or modifying product container images.

## Data Adapters (`adapters/`)

OntoPlato ships with built-in open-source data adapters and loads additional adapters via Java SPI (`io.ontomato.dataengine.dataAdapter.DataAdapterProvider`). This repository hosts external data adapters whose vendor JDBC drivers are downloaded from Maven Central at build time rather than committed to the repository:

| Adapter | Database | Module Path | Version | Vendor JDBC Driver (Maven Central) |
| --- | --- | --- | --- | --- |
| `dm` | Dameng (DM) | `adapters/dm` | `1.0.0` | `com.dameng:DmJdbcDriver18:8.1.3.140` |
| `db2` | IBM DB2 | `adapters/db2` | `1.0.0` | `com.ibm.db2:jcc:11.5.9.0` |
| `oracle` | Oracle Database | `adapters/oracle` | `1.0.0` | `com.oracle.database.jdbc:ojdbc8:21.15.0.0` |

Each adapter maintains its own independent `<version>` in `adapters/<name>/pom.xml`.

## Building from Source

Prerequisites: Java 21+, Git, Python 3, and network access to GitHub and Maven Central.

`scripts/build-adapter.sh` shallow-fetches the target [OntoPlato](https://github.com/ontomato-ai/OntoPlato) ref (`--product-ref`), installs `io.ontomato:data-engine-core` locally, runs adapter unit tests, and builds architecture-independent plugin bundles (valid for both `amd64` and `arm64`):

```bash
# Build all three adapters against OntoPlato main
bash scripts/build-adapter.sh all --product-ref main --out ./dist/adapters

# Build a single adapter against a specific OntoPlato tag or commit
bash scripts/build-adapter.sh dm --product-ref v5.0.0-preview.5 --out ./dist/adapters

# Run unit tests only without staging output directories or archives
bash scripts/build-adapter.sh all --product-ref main --test-only
```

For each requested adapter, the script produces:

- `<out>/<name>/` — ready-to-deploy plugin subdirectory containing:
  - `ontoplato-adapter-<name>-<version>-api<N>.jar` (Java SPI registration + `OntoPlato-Adapter-Api-Version` manifest header)
  - Vendor JDBC driver JAR downloaded from Maven Central (kept unshaded as a separate JAR so driver signatures remain intact)
- `<out>/ontoplato-adapter-<name>-<version>-api<N>.tar.gz` — offline archive extracting directly to `<name>/`

## Installing into a Deployment

Each plugin must live in its own subdirectory under `<deploy-dir>/backend_data/adapters/` (mounted at `/deploy/adapters/` inside the `datarag` container). Loose JARs placed directly under `backend_data/adapters/` are ignored.

### Option A: From a local offline build (includes vendor JDBC driver)

```bash
mkdir -p <deploy-dir>/backend_data/adapters
tar -xzf ./dist/adapters/ontoplato-adapter-dm-1.0.0-api1.tar.gz -C <deploy-dir>/backend_data/adapters/
cd <deploy-dir> && docker compose restart datarag
```

### Option B: From a GitHub Release

GitHub Release assets contain **only the adapter plugin JAR** (vendor JDBC drivers are not redistributed in Releases):

1. Download `ontoplato-adapter-<name>-<version>-api<N>.jar` from [Releases](https://github.com/ontomato-ai/ontoplato-plugins/releases).
2. Download the matching vendor JDBC driver JAR (see the table above) from Maven Central or the database vendor.
3. Place both JARs in `<deploy-dir>/backend_data/adapters/<name>/`:

```text
<deploy-dir>/backend_data/adapters/
└── dm/
    ├── ontoplato-adapter-dm-1.0.0-api1.jar
    └── DmJdbcDriver18-8.1.3.140.jar
```

4. Restart the data engine:

```bash
cd <deploy-dir> && docker compose restart datarag
```

### Uninstalling

Remove `<deploy-dir>/backend_data/adapters/<name>/` and restart `datarag`.

## Checking API Version Compatibility

Data adapter plugins are matched by **adapter plugin API version** (`DataAdapterPluginApi.VERSION`, currently `1`), not by OntoPlato patch versions. As long as the API version is unchanged, an already-built plugin continues to work across OntoPlato upgrades without rebuilding.

1. Check the API version declared by a plugin JAR:

```bash
unzip -p ontoplato-adapter-dm-1.0.0-api1.jar META-INF/MANIFEST.MF | grep -E 'OntoPlato-Adapter-Api-Version|Implementation-Version'
```

2. Check the API version expected by your `ontoplato-data-engine` image:

```bash
docker inspect --format '{{ index .Config.Labels "io.ontomato.adapter-api-version" }}' <data-engine-image>
```

The two integer values must match. If a plugin's `OntoPlato-Adapter-Api-Version` is missing or does not match the running engine, OntoPlato skips only that plugin subdirectory, logs the exact mismatch at startup, and continues starting all other adapters normally.

## Releases and CI

- **CI**: Every push to `main` and every pull request builds and tests all adapters against `ontomato-ai/OntoPlato` `develop`, so breaking changes to the adapter interface surface early.
- **Releases**: Pushing a tag named `<adapter>-v<version>` (for example `dm-v1.0.0`, matching `<version>` in `adapters/<adapter>/pom.xml`) builds and tests that adapter against OntoPlato `main` and publishes a GitHub Release with only the adapter JAR attached.

## License

This repository is licensed under the [Apache License 2.0](LICENSE). Third-party vendor JDBC drivers downloaded from Maven Central during local builds remain subject to their respective vendor licenses.
