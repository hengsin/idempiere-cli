# Eclipse-Free Development and Debugging Loop

Run, reload, test, and debug iDempiere core and multi-plugin stacks (for example core + `idempiere-rest` + `idempiere-mcp`) from the terminal using any LSP/DAP editor (VS Code, Antigravity, Zed, Neovim) or AI coding agent without Eclipse PDE.

## Prerequisites

- Built iDempiere core checkout (`./mvnw verify` completed so `org.idempiere.p2/target/products/org.adempiere.server.product/...` exists)
- Local `idempiere.properties`, `idempiereEnv.properties`, `jettyhome/`, and `hazelcast.xml` configured in the iDempiere checkout
- Optional plugin checkouts or built p2 repositories

If you are starting on a fresh machine (including headless Linux or SSH servers), you can bootstrap the entire environment without downloading Eclipse:

```bash
# Bootstrap source, Docker PostgreSQL, starter idempiere.dev.yaml, and VS Code / Zed configs
idempiere-cli setup-dev-env --ide=vscode --with-docker --non-interactive
# Alternatives: --ide=zed or --ide=none
```

## 1. Create `idempiere.dev.yaml`

Place `idempiere.dev.yaml` in your workspace directory:

```yaml
runtime:
  idempiere: ../idempiere
  jdwp:
    port: 5005
    suspend: false
  osgiConsolePort: 12612
  debugTimeoutMs: 3600000

# Optional: mount modified core bundles live over the built product JARs
# coreOverrides:
#   - auto
#   - org.adempiere.base

plugins:
  # Prebuilt p2 repository artifact (zero JAR copying, attaches sibling *-sources.jar on ide sync)
  - id: com.trekglobal.idempiere.rest.api
    source: p2:file://../idempiere-rest/com.trekglobal.idempiere.extensions.p2/target/repository
    startLevel: 5
    autoStart: true

  # Local source plugin (live classes mounted via dev.properties)
  - id: org.idempiere.mcp.server
    path: ../../idempiere-master/idempiere-mcp/org.idempiere.mcp.server
    startLevel: 5
    autoStart: true

env:
  MCP_CORS_ORIGIN: "*"
```

## 2. Synchronize Editor Classpaths and Debug Configs

`eclipse.jdt.ls` (used by VS Code, Antigravity, Zed, and Neovim) does not natively resolve `org.eclipse.pde.core.requiredPlugins` from Tycho target platforms. `ide sync` resolves OSGi `Require-Bundle`, `Import-Package`, `Fragment-Host` class providers, and `-sources.jar` attachments into explicit `.classpath` entries and generates editor attach configs:

```bash
idempiere-cli ide sync
```

This generates:
- Updated `.classpath` for each `path:` plugin and `coreOverrides` module (original `.classpath` files are backed up once in `.idp/backups/`)
- `.vscode/launch.json` (JDWP attach on port `5005` and test attach on port `5006`)
- `.zed/debug.json`
- `idempiere-dev.code-workspace` (multi-root workspace with Hot Code Replace enabled)

Before committing changes in tracked plugin repositories, restore the original PDE `.classpath` files cleanly:

```bash
idempiere-cli ide restore
```

## 3. Launch Equinox with JDWP and OSGi Diagnostics

Preview the generated overlay and launch command without starting the server:

```bash
idempiere-cli dev --debug --dry-run
```

Boot Equinox from the ephemeral overlay under `.idp/runtime/<profile>/` (the base iDempiere product is never modified):

```bash
# Launch with JDWP, stretched Jetty idle timeouts, post-boot OSGi diag, and live watch-compile-reload
idempiere-cli dev --debug --watch

# Compile local source plugins before booting and wait for debugger at startup (Activator breakpoints)
idempiere-cli dev --build --debug --suspend

# Reset Equinox OSGi state cache on startup
idempiere-cli dev --debug --clean
```

Once Equinox starts, `dev` connects to the Equinox Gogo console (`localhost:12612`), verifies all declared plugins and `coreOverrides`, and automatically runs `diag <id>` on any bundle stuck in `INSTALLED`.

## 4. Edit, Compile, Reload, and OSGi Console

For method-body edits while attached via JDWP, your editor's Hot Code Replace updates running classes in place.

For structural changes (`MANIFEST.MF`, `OSGI-INF`, new classes, or edits made by AI agents on disk), either run with `dev --watch` or trigger reload manually:

```bash
# Compile a single bundle and trigger OSGi update + refresh + start + diag
idempiere-cli reload org.idempiere.mcp.server --build

# Check overall bundle health and diagnose any unresolved bundles
idempiere-cli reload --status

# Run any ad-hoc Equinox/Gogo command without manual telnet negotiation
idempiere-cli osgi ss mcp
idempiere-cli osgi diag 390
```

## 5. REST & MCP Debugging Helpers

```bash
# Obtain a scoped REST JWT bearer token (two-step POST + PUT /api/v1/auth/tokens)
eval $(idempiere-cli rest token -u SuperUser -p System --client GardenWorld --export)

# Or print structured JSON with clientId/roleId/organizationId
idempiere-cli rest token --json

# Wait for local /mcp/ readiness and launch @modelcontextprotocol/inspector
idempiere-cli mcp inspect --with-token
```

## 6. Run Headless Unit Tests (with Optional Debugger Attach)

Run JUnit/OSGi tests in `org.idempiere.test` (automatically supplying the required 25-module Tycho `-pl` reactor list) or in a plugin repository:

```bash
# Run a single test class or method
idempiere-cli test PoExporterTest#testExport

# Suspend test JVM on JDWP port 5006 so VS Code / Zed can attach
idempiere-cli test PoExporterTest --debug

# Preview the exact Maven command
idempiere-cli test PoExporterTest --debug --dry-run
```
