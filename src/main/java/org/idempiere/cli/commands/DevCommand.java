package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.BundleBuildService;
import org.idempiere.cli.service.BundleWatchService;
import org.idempiere.cli.service.DevConfigService;
import org.idempiere.cli.service.EquinoxOverlayService;
import org.idempiere.cli.service.IdeSyncService;
import org.idempiere.cli.service.OsgiConsoleClient;
import org.idempiere.cli.service.OsgiManifestReader;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.Closeable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Boots iDempiere Equinox directly from an ephemeral, non-mutating overlay defined in
 * {@code idempiere.dev.yaml}, decoupling runtime execution from Eclipse PDE.
 */
@Command(
        name = "dev",
        description = "Launch iDempiere Equinox from an ephemeral multi-plugin overlay (no Eclipse PDE required)",
        mixinStandardHelpOptions = true,
        subcommands = {
                DevCommand.InitSubcommand.class
        }
)
public class DevCommand implements Callable<Integer> {

    @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
    Path configPath;

    @Option(names = {"--debug"}, description = "Enable JDWP remote debugging and stretched Jetty timeouts")
    boolean debug;

    @Option(names = {"--suspend"}, description = "Suspend JVM until debugger attaches (implies --debug)")
    boolean suspend;

    @Option(names = {"--debug-port"}, description = "Override JDWP debug port (default from config or 5005)")
    Integer debugPort;

    @Option(names = {"--build"}, description = "Compile local path: plugins and coreOverrides before booting")
    boolean build;

    @Option(names = {"--clean"}, description = "Pass -clean to Equinox to reset OSGi cached state")
    boolean clean;

    @Option(names = {"--dry-run"}, description = "Generate overlay and print launch command without starting Equinox")
    boolean dryRun;

    @Option(names = {"--no-diag"}, description = "Skip automated post-boot OSGi diag check")
    boolean noDiag;

    @Option(names = {"--watch"}, description = "Watch local source plugins and coreOverrides, auto-compiling and reloading on edits")
    boolean watch;

    @Inject
    DevConfigService devConfigService;

    @Inject
    EquinoxOverlayService overlayService;

    @Inject
    OsgiConsoleClient osgiConsoleClient;

    @Inject
    OsgiManifestReader manifestReader;

    @Inject
    BundleBuildService bundleBuildService;

    @Inject
    BundleWatchService bundleWatchService;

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

            // Optional pre-boot compilation
            if (build) {
                List<Path> coreOverrides = devConfigService.resolveCoreOverridePaths(config, runtime.idempiereRoot());
                if (!coreOverrides.isEmpty()) {
                    if (!bundleBuildService.buildCoreModules(runtime.idempiereRoot(), coreOverrides)) {
                        System.err.println("Error: Failed to compile coreOverrides.");
                        return ExitCodes.IO_ERROR;
                    }
                }
                for (DevConfig.PluginEntry plugin : config.getPlugins()) {
                    if (plugin.isLocalPath()) {
                        Path pluginDir = config.resolvePath(plugin.getPath());
                        if (!bundleBuildService.buildExternalPlugin(pluginDir, runtime.idempiereRoot())) {
                            System.err.println("Error: Failed to compile plugin " + plugin.getId());
                            return ExitCodes.IO_ERROR;
                        }
                    }
                }
            }

            EquinoxOverlayService.OverlayResult overlay = overlayService.buildOverlay(config, runtime);

            boolean effectiveDebug = debug || suspend;
            boolean effectiveSuspend = suspend || (effectiveDebug && config.getRuntime().getJdwp().isSuspend());
            int effectivePort = debugPort != null ? debugPort : config.getRuntime().getJdwp().getPort();

            List<String> command = overlayService.buildLaunchCommand(
                    config, runtime, overlay, effectiveDebug, effectiveSuspend, effectivePort, clean);

            printBanner(config, runtime, overlay, effectiveDebug, effectiveSuspend, effectivePort);

            if (dryRun) {
                System.out.println("Dry-run launch command:");
                System.out.println("  " + String.join(" ", command));
                return ExitCodes.SUCCESS;
            }

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(runtime.workDir().toFile());
            pb.inheritIO();
            if (!config.getEnv().isEmpty()) {
                pb.environment().putAll(config.getEnv());
            }

            Process process = pb.start();
            Thread shutdownHook = new Thread(() -> {
                if (process.isAlive()) {
                    process.destroy();
                }
            }, "idempiere-dev-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdownHook);

            // Automated post-boot OSGi diag check
            int consolePort = config.getRuntime().getOsgiConsolePort();
            String consoleHost = config.getRuntime().getOsgiConsoleHost();
            if (!noDiag && consolePort > 0) {
                Set<String> expectedBsns = collectExpectedBsns(config, runtime);
                Thread diagThread = new Thread(
                        () -> runPostBootDiag(consoleHost, consolePort, expectedBsns, process),
                        "idempiere-osgi-diag");
                diagThread.setDaemon(true);
                diagThread.start();
            }

            Closeable watcher = null;
            if (watch) {
                watcher = bundleWatchService.startWatching(config, runtime, consoleHost, consolePort, process);
            }

            int exitCode = process.waitFor();
            if (watcher != null) {
                watcher.close();
            }
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM already shutting down
            }
            return exitCode == 0 ? ExitCodes.SUCCESS : ExitCodes.IO_ERROR;
        } catch (IllegalArgumentException e) {
            System.err.println("Configuration error: " + e.getMessage());
            return ExitCodes.VALIDATION_ERROR;
        } catch (Exception e) {
            System.err.println("Error launching iDempiere dev runtime: " + e.getMessage());
            return ExitCodes.IO_ERROR;
        }
    }

    private Set<String> collectExpectedBsns(DevConfig config, DevConfigService.ResolvedRuntime runtime) {
        Set<String> bsns = new LinkedHashSet<>();
        for (Path coreDir : devConfigService.resolveCoreOverridePaths(config, runtime.idempiereRoot())) {
            manifestReader.read(coreDir).ifPresent(m -> bsns.add(m.symbolicName()));
        }
        for (DevConfig.PluginEntry p : config.getPlugins()) {
            if (p.isLocalPath()) {
                manifestReader.read(config.resolvePath(p.getPath())).ifPresent(m -> bsns.add(m.symbolicName()));
            } else if (p.getId() != null && !p.getId().isBlank()) {
                bsns.add(p.getId());
            }
        }
        return bsns;
    }

    private void runPostBootDiag(String host, int port, Set<String> expectedBsns, Process process) {
        if (!osgiConsoleClient.waitUntilReady(host, port, 90) || !process.isAlive()) {
            return;
        }
        // Give SimpleConfigurator a brief moment to finish starting bundles
        try {
            Thread.sleep(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!process.isAlive()) {
            return;
        }
        try {
            List<OsgiConsoleClient.BundleStatus> allBundles = osgiConsoleClient.listBundles(host, port, null);
            List<OsgiConsoleClient.BundleStatus> installed = allBundles.stream()
                    .filter(OsgiConsoleClient.BundleStatus::isInstalledOnly)
                    .toList();

            System.out.println("\n[idp diag] OSGi console ready on " + host + ":" + port
                    + " (" + allBundles.size() + " bundles loaded)");
            for (String bsn : expectedBsns) {
                List<OsgiConsoleClient.BundleStatus> matches = allBundles.stream()
                        .filter(b -> b.name().equals(bsn) || b.name().startsWith(bsn + "_"))
                        .toList();
                if (matches.isEmpty()) {
                    System.out.println("  [MISSING] " + bsn);
                } else {
                    for (OsgiConsoleClient.BundleStatus status : matches) {
                        System.out.println("  [" + status.state() + "] " + status.name() + " (id=" + status.id() + ")");
                    }
                }
            }
            if (!installed.isEmpty()) {
                System.out.println("[idp diag] Unresolved (INSTALLED) bundles detected:");
                for (OsgiConsoleClient.BundleStatus bad : installed) {
                    System.out.println("  --- diag " + bad.id() + " (" + bad.name() + ") ---");
                    String diagOut = osgiConsoleClient.diagnose(host, port, bad.id());
                    System.out.println("  " + diagOut.replace("\n", "\n  "));
                }
            } else {
                System.out.println("[idp diag] No unresolved INSTALLED bundles.");
            }
        } catch (Exception e) {
            System.err.println("[idp diag] Warning: OSGi diagnostic check failed: " + e.getMessage());
        }
    }

    private void printBanner(
            DevConfig config,
            DevConfigService.ResolvedRuntime runtime,
            EquinoxOverlayService.OverlayResult overlay,
            boolean debug,
            boolean suspend,
            int debugPort
    ) {
        System.out.println("iDempiere Dev Overlay");
        System.out.println("==========================================");
        System.out.println("  Config:       " + config.getConfigFile());
        System.out.println("  Product:      " + runtime.productDir());
        System.out.println("  WorkDir:      " + runtime.workDir());
        System.out.println("  Overlay:      " + overlay.overlayDir());
        System.out.println("  Bundles:      " + overlay.totalBundles());
        System.out.println("  OSGi Console: " + config.getRuntime().getOsgiConsoleHost()
                + ":" + config.getRuntime().getOsgiConsolePort());
        if (debug) {
            System.out.println("  JDWP:         localhost:" + debugPort
                    + (suspend ? " (suspend=y, waiting for debugger)" : " (suspend=n)"));
            System.out.println("  Debug Timeout:" + " Jetty idleTimeout=" + config.getRuntime().getDebugTimeoutMs() + "ms");
        }
        if (!overlay.addedP2Bundles().isEmpty()) {
            System.out.println("  p2 Bundles:");
            for (String b : overlay.addedP2Bundles()) {
                System.out.println("    + " + b);
            }
        }
        if (!overlay.mountedSourceBundles().isEmpty()) {
            System.out.println("  Live Source Bundles (dev.properties):");
            for (String b : overlay.mountedSourceBundles()) {
                System.out.println("    * " + b);
            }
        }
        if (!overlay.warnings().isEmpty()) {
            System.out.println("  Warnings:");
            for (String w : overlay.warnings()) {
                System.out.println("    ! " + w);
            }
        }
        System.out.println();
    }

    @Command(
            name = "init",
            description = "Generate idempiere.dev.yaml (pass specific folders to scan, or use --scan / -i)",
            mixinStandardHelpOptions = true
    )
    public static class InitSubcommand implements Callable<Integer> {

        @Parameters(arity = "0..*",
                description = "Specific directories to scan (e.g. idempiere idempiere-rest idempiere-mcp). When omitted, subfolders are NOT scanned unless --scan or -i is passed.")
        List<Path> scanTargets = new ArrayList<>();

        @Option(names = {"--dir"}, description = "Workspace directory where idempiere.dev.yaml will be written (default: current directory)",
                defaultValue = ".")
        Path workspaceDir;

        @Option(names = {"--idempiere"}, description = "Explicit path to iDempiere core checkout or prebuilt server product")
        Path idempiereDir;

        @Option(names = {"--plugin"}, description = "Add local source plugin directory (repeatable)")
        List<Path> plugins = new ArrayList<>();

        @Option(names = {"--p2"}, description = "Add prebuilt p2 repository directory (repeatable)")
        List<Path> p2Repos = new ArrayList<>();

        @Option(names = {"--core-overrides"}, split = ",",
                description = "Comma-separated core overrides to enable (e.g. auto or org.adempiere.base)")
        List<String> coreOverrides = new ArrayList<>();

        @Option(names = {"--debug-port"}, description = "JDWP debug port (default: 5005)", defaultValue = "5005")
        int debugPort;

        @Option(names = {"--osgi-port"}, description = "OSGi telnet console port (default: 12612)", defaultValue = "12612")
        int osgiPort;

        @Option(names = {"--scan"}, description = "Scan all immediate subdirectories for plugins and p2 repos")
        boolean scanAll;

        @Option(names = {"-i", "--interactive"}, description = "Scan subdirectories and interactively select which plugins to include")
        boolean interactive;

        @Option(names = {"--exclude"}, split = ",",
                description = "Comma-separated folder names or Bundle-SymbolicNames to skip during scan")
        List<String> excludeNames = new ArrayList<>();

        @Option(names = {"--sync"}, description = "Immediately run 'ide sync' after generating idempiere.dev.yaml")
        boolean syncAfter;

        @Option(names = {"--force"}, description = "Overwrite an existing idempiere.dev.yaml")
        boolean force;

        @Inject
        DevConfigService devConfigService;

        @Inject
        IdeSyncService ideSyncService;

        @Override
        public Integer call() {
            try {
                Path targetDir = workspaceDir.toAbsolutePath().normalize();
                if (!Files.isDirectory(targetDir)) {
                    System.err.println("Error: Workspace directory does not exist: " + targetDir);
                    return ExitCodes.STATE_ERROR;
                }
                Path outFile = targetDir.resolve(DevConfigService.DEFAULT_CONFIG_FILE);
                if (Files.exists(outFile) && !force) {
                    System.err.println("Error: " + outFile + " already exists. Use --force to overwrite.");
                    return ExitCodes.STATE_ERROR;
                }

                boolean effectiveScanAll = scanAll || (interactive && scanTargets.isEmpty());
                DevConfigService.DiscoveryResult discovery = devConfigService.discoverWorkspace(
                        targetDir, idempiereDir, plugins, p2Repos, scanTargets, effectiveScanAll, excludeNames);

                if (interactive && !discovery.plugins().isEmpty()) {
                    List<DevConfigService.DiscoveredPlugin> selected = new ArrayList<>();
                    @SuppressWarnings("resource")
                    Scanner scanner = new Scanner(System.in);
                    System.out.println("Select plugins to include in idempiere.dev.yaml:");
                    for (DevConfigService.DiscoveredPlugin p : discovery.plugins()) {
                        String loc = p.source() != null ? p.source() : p.path();
                        System.out.print("  Include " + p.id() + " (" + loc + ")? [Y/n] ");
                        String answer = scanner.hasNextLine() ? scanner.nextLine().trim() : "y";
                        if (!answer.equalsIgnoreCase("n") && !answer.equalsIgnoreCase("no")) {
                            selected.add(p);
                        }
                    }
                    discovery = new DevConfigService.DiscoveryResult(discovery.idempiereDir(), selected);
                }

                if (discovery.idempiereDir() == null) {
                    System.err.println("Warning: Could not auto-detect an iDempiere directory under " + targetDir
                            + ". Writing placeholder './idempiere' (edit runtime.idempiere or pass --idempiere).");
                }

                String yaml = devConfigService.renderDevYaml(targetDir, discovery, coreOverrides, debugPort, osgiPort);
                Files.writeString(outFile, yaml, StandardCharsets.UTF_8);

                System.out.println("Created: " + outFile);
                System.out.println("  iDempiere: " + (discovery.idempiereDir() != null ? discovery.idempiereDir() : "./idempiere (placeholder)"));
                System.out.println("  Plugins (" + discovery.plugins().size() + "):");
                for (DevConfigService.DiscoveredPlugin p : discovery.plugins()) {
                    String loc = p.source() != null ? p.source() : p.path();
                    System.out.println("    - " + p.id() + " (" + loc + ")");
                }

                if (syncAfter) {
                    DevConfig loaded = devConfigService.load(outFile);
                    DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(loaded);
                    ideSyncService.sync(loaded, runtime, "all", "idempiere-dev.code-workspace");
                    System.out.println("IDE sync completed.");
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error generating idempiere.dev.yaml: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }
}
