package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.DevConfigService;
import org.idempiere.cli.service.IdeSyncService;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Synchronizes JDT LS {@code .classpath} files and editor debug/workspace configs
 * for VS Code, Antigravity, Zed, and Neovim without Eclipse PDE.
 */
@Command(
        name = "ide",
        description = "Synchronize or restore IDE classpaths and debug configs (VS Code, Zed, JDT LS)",
        mixinStandardHelpOptions = true,
        subcommands = {
                IdeCommand.SyncSubcommand.class,
                IdeCommand.RestoreSubcommand.class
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
}
