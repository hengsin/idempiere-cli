package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.DevConfigService;
import org.idempiere.cli.service.IdeSyncService;
import org.idempiere.cli.service.OsgiManifestReader;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Synchronizes JDT LS {@code .classpath} files and editor debug/workspace configs
 * for VS Code, Antigravity, Zed, and Neovim without Eclipse PDE.
 */
@Command(
        name = "ide",
        description = "Synchronize or restore IDE classpaths, debug configs, and AI agent instructions",
        mixinStandardHelpOptions = true,
        subcommands = {
                IdeCommand.SyncSubcommand.class,
                IdeCommand.RestoreSubcommand.class,
                IdeCommand.AiInitSubcommand.class
        }
)
public class IdeCommand {

    @Command(
            name = "sync",
            description = "Resolve OSGi dependencies into JDT LS .classpath and generate editor debug configs",
            mixinStandardHelpOptions = true
    )
    public static class SyncSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
        Path configPath;

        @Option(names = {"--ide"}, description = "Target editor configs: all, vscode, zed (default: all)",
                defaultValue = "all")
        String ide;

        @Option(names = {"--workspace-file"}, description = "Output .code-workspace filename",
                defaultValue = "idempiere-dev.code-workspace")
        String workspaceFile;

        @Inject
        DevConfigService devConfigService;

        @Inject
        IdeSyncService ideSyncService;

        @Override
        public Integer call() {
            try {
                Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
                if (found.isEmpty()) {
                    System.err.println("Error: Could not find idempiere.dev.yaml"
                            + (configPath != null ? " at " + configPath : " in current or parent directories."));
                    return ExitCodes.STATE_ERROR;
                }

                DevConfig config = devConfigService.load(found.get());
                DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(config);
                IdeSyncService.SyncResult result = ideSyncService.sync(config, runtime, ide, workspaceFile);

                System.out.println("IDE Sync Complete");
                System.out.println("==========================================");
                System.out.println("  Synced .classpath files (" + result.syncedClasspaths().size() + "):");
                for (Path p : result.syncedClasspaths()) {
                    System.out.println("    * " + p);
                }
                System.out.println("  Generated editor configs (" + result.generatedEditorFiles().size() + "):");
                for (Path p : result.generatedEditorFiles()) {
                    System.out.println("    + " + p);
                }
                System.out.println("  Backups saved in: " + result.backupDir());
                System.out.println("  Tip: Run 'idempiere-cli ide restore' before committing if .classpath is tracked in Git.");

                if (!result.unresolvedDependencies().isEmpty()) {
                    System.out.println("\n  Unresolved OSGi entries (" + result.unresolvedDependencies().size() + "):");
                    for (String u : result.unresolvedDependencies()) {
                        System.out.println("    ! " + u);
                    }
                }
                return ExitCodes.SUCCESS;
            } catch (IllegalArgumentException e) {
                System.err.println("Configuration error: " + e.getMessage());
                return ExitCodes.VALIDATION_ERROR;
            } catch (Exception e) {
                System.err.println("Error during ide sync: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "restore",
            description = "Restore original .classpath files backed up by 'ide sync'",
            mixinStandardHelpOptions = true
    )
    public static class RestoreSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
        Path configPath;

        @Inject
        DevConfigService devConfigService;

        @Inject
        IdeSyncService ideSyncService;

        @Override
        public Integer call() {
            try {
                Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
                if (found.isEmpty()) {
                    System.err.println("Error: Could not find idempiere.dev.yaml");
                    return ExitCodes.STATE_ERROR;
                }
                DevConfig config = devConfigService.load(found.get());
                IdeSyncService.RestoreResult result = ideSyncService.restore(config);
                for (Path p : result.restoredFiles()) {
                    System.out.println("  Restored: " + p);
                }
                for (String w : result.warnings()) {
                    System.out.println("  Warning: " + w);
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error restoring .classpath files: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "ai-init",
            description = "Scaffold AGENTS.md (and optional CLAUDE.md/GEMINI.md pointers) for Eclipse-free agentic development",
            mixinStandardHelpOptions = true
    )
    public static class AiInitSubcommand implements Callable<Integer> {

        @Option(names = {"--dir"}, description = "Target plugin or workspace directory (default: current directory)",
                defaultValue = ".")
        Path targetDir;

        @Option(names = {"--force"}, description = "Overwrite existing AGENTS.md / pointer files")
        boolean force;

        @Option(names = {"--no-pointers"}, description = "Do not create CLAUDE.md and GEMINI.md pointer files")
        boolean noPointers;

        @Inject
        OsgiManifestReader manifestReader;

        @Override
        public Integer call() {
            try {
                Path dir = targetDir.toAbsolutePath().normalize();
                if (!Files.isDirectory(dir)) {
                    System.err.println("Error: Target directory does not exist: " + dir);
                    return ExitCodes.STATE_ERROR;
                }

                Optional<OsgiManifestReader.BundleMetadata> metaOpt = manifestReader.read(dir);
                String bundleName = metaOpt.map(OsgiManifestReader.BundleMetadata::symbolicName)
                        .orElse(dir.getFileName().toString());
                boolean isPlugin = metaOpt.isPresent();

                Path agentsMd = dir.resolve("AGENTS.md");
                if (Files.exists(agentsMd) && !force) {
                    System.out.println("Skipped existing " + agentsMd + " (use --force to overwrite).");
                } else {
                    Files.writeString(agentsMd, renderAgentsMd(bundleName, isPlugin), StandardCharsets.UTF_8);
                    System.out.println("Created: " + agentsMd);
                }

                if (!noPointers) {
                    String pointer = "# Agent instructions\n\nRead and follow [AGENTS.md](AGENTS.md).\n";
                    for (String name : new String[]{"CLAUDE.md", "GEMINI.md"}) {
                        Path ptr = dir.resolve(name);
                        if (Files.exists(ptr) && !force) {
                            System.out.println("Skipped existing " + ptr + " (use --force to overwrite).");
                        } else {
                            Files.writeString(ptr, pointer, StandardCharsets.UTF_8);
                            System.out.println("Created: " + ptr);
                        }
                    }
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error scaffolding AI agent rules: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }

        public static String renderAgentsMd(String bundleName, boolean isPlugin) {
            return """
                    # AGENTS.md — %s

                    Guidance for AI coding agents (Codex, Antigravity, Claude Code, OpenCode) working on this iDempiere %s without Eclipse PDE.

                    ## Development Loop (`idempiere-cli`)

                    - **Validate & check OSGi deps:** `idempiere-cli validate --strict` and `idempiere-cli deps`
                    - **Boot Equinox with live reload & JDWP (port 5005):** `idempiere-cli dev --debug --watch`
                    - **Compile & reload this bundle in running Equinox:** `idempiere-cli reload %s --build`
                    - **Inspect OSGi state or diagnose unresolved bundles:** `idempiere-cli reload --status` or `idempiere-cli osgi ss %s`
                    - **Run headless tests (optional JDWP 5006):** `idempiere-cli test [TestClass#method] [--debug]`
                    - **Sync/restore JDT LS `.classpath` for VS Code / Zed:** `idempiere-cli ide sync` / `idempiere-cli ide restore`
                    - **REST & MCP helpers:** `idempiere-cli rest token --export`, `idempiere-cli mcp inspect --with-token`
                    - **DB safety & 2Pack:** `idempiere-cli db snapshot before-change`, `idempiere-cli db migrate`, `idempiere-cli pack normalize <zip>`, `idempiere-cli pack apply <dir>`

                    ## Guardrails

                    1. **Never print or commit secrets:** Do not log or commit `idempiere.properties`, `idempiereEnv.properties`, or bearer tokens.
                    2. **Restore `.classpath` before committing:** Run `idempiere-cli ide restore` if `.classpath` is tracked in Git.
                    3. **OSGi manifests & DS:** Keep `META-INF/MANIFEST.MF` (`Require-Bundle`, `Import-Package`) and `OSGI-INF/*.xml` in sync; verify with `idempiere-cli reload --status` (0 `INSTALLED` bundles).
                    4. **Database portability:** Write SQL compatible with both PostgreSQL and Oracle, and take a `db snapshot` before testing destructive AD/2Pack changes.
                    """.formatted(bundleName, isPlugin ? "OSGi plugin" : "workspace", bundleName, bundleName);
        }
    }
}
