package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Loads {@code idempiere.dev.yaml} using reflection-free map parsing (GraalVM native-image safe)
 * and resolves the underlying iDempiere product, working directory, and launcher artifacts.
 */
@ApplicationScoped
public class DevConfigService {

    public static final String DEFAULT_CONFIG_FILE = "idempiere.dev.yaml";
    public static final String ALT_CONFIG_FILE = "idempiere.dev.yml";
    private static final String PRODUCT_REL_PREFIX = "org.idempiere.p2/target/products/org.adempiere.server.product";
    private static final String BUNDLES_INFO_REL = "configuration/org.eclipse.equinox.simpleconfigurator/bundles.info";
    private static final String CONFIG_INI_REL = "configuration/config.ini";

    @Inject
    ProcessRunner processRunner;

    /**
     * Resolved concrete filesystem locations for an iDempiere runtime.
     */
    public record ResolvedRuntime(
            Path idempiereRoot,
            Path productDir,
            Path workDir,
            Path bundlesInfo,
            Path configIni,
            Path launcherJar,
            Path p2RepositoryDir
    ) {
    }

    /**
     * Locates {@code idempiere.dev.yaml} from an explicit path or by searching upward from {@code startDir}.
     */
    public Optional<Path> findConfigFile(Path explicitPath, Path startDir) {
        if (explicitPath != null) {
            Path resolved = explicitPath.toAbsolutePath().normalize();
            return Files.isRegularFile(resolved) ? Optional.of(resolved) : Optional.empty();
        }
        Path current = (startDir != null ? startDir : Path.of(".")).toAbsolutePath().normalize();
        while (current != null) {
            Path yaml = current.resolve(DEFAULT_CONFIG_FILE);
            if (Files.isRegularFile(yaml)) {
                return Optional.of(yaml);
            }
            Path yml = current.resolve(ALT_CONFIG_FILE);
            if (Files.isRegularFile(yml)) {
                return Optional.of(yml);
            }
            current = current.getParent();
        }
        return Optional.empty();
    }

    /**
     * Parses a {@code idempiere.dev.yaml} file into a {@link DevConfig}.
     */
    @SuppressWarnings("unchecked")
    public DevConfig load(Path configFile) throws IOException {
        if (configFile == null || !Files.isRegularFile(configFile)) {
            throw new IOException("Dev config file not found: " + configFile);
        }
        Path normalized = configFile.toAbsolutePath().normalize();
        String content = Files.readString(normalized);
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Object raw = yaml.load(content);

        DevConfig config = new DevConfig();
        config.setConfigFile(normalized);

        if (raw == null) {
            return config;
        }
        if (!(raw instanceof Map<?, ?> rootMap)) {
            throw new IllegalArgumentException("Expected top-level YAML mapping in " + normalized);
        }

        // runtime
        Object runtimeObj = rootMap.get("runtime");
        if (runtimeObj instanceof Map<?, ?> rtMap) {
            DevConfig.RuntimeConfig rt = config.getRuntime();
            rt.setIdempiere(asString(rtMap.get("idempiere")));
            rt.setWorkDir(asString(rtMap.get("workDir")));
            rt.setProductDir(asString(rtMap.get("productDir")));
            String profile = asString(rtMap.get("profile"));
            if (profile != null) {
                rt.setProfile(profile);
            }
            String consoleHost = asString(rtMap.get("osgiConsoleHost"));
            if (consoleHost != null) {
                rt.setOsgiConsoleHost(consoleHost);
            }
            Integer consolePort = asInt(rtMap.get("osgiConsolePort"));
            if (consolePort != null) {
                rt.setOsgiConsolePort(consolePort);
            }
            Integer debugTimeoutMs = asInt(rtMap.get("debugTimeoutMs"));
            if (debugTimeoutMs != null) {
                rt.setDebugTimeoutMs(debugTimeoutMs);
            }

            Object jdwpObj = rtMap.get("jdwp");
            if (jdwpObj instanceof Map<?, ?> jdwpMap) {
                Integer port = asInt(jdwpMap.get("port"));
                if (port != null) {
                    rt.getJdwp().setPort(port);
                }
                Boolean suspend = asBoolean(jdwpMap.get("suspend"));
                if (suspend != null) {
                    rt.getJdwp().setSuspend(suspend);
                }
            }

            Object vmArgsObj = rtMap.get("vmArgs");
            if (vmArgsObj instanceof List<?> vmList) {
                List<String> vmArgs = new ArrayList<>();
                for (Object item : vmList) {
                    String s = asString(item);
                    if (s != null && !s.isBlank()) {
                        vmArgs.add(s);
                    }
                }
                rt.setVmArgs(vmArgs);
            }
        }

        // coreOverrides
        Object coreOverridesObj = rootMap.get("coreOverrides");
        if (coreOverridesObj instanceof List<?> list) {
            List<String> overrides = new ArrayList<>();
            for (Object item : list) {
                String s = asString(item);
                if (s != null && !s.isBlank()) {
                    overrides.add(s);
                }
            }
            config.setCoreOverrides(overrides);
        } else if (coreOverridesObj instanceof String s && !s.isBlank()) {
            config.setCoreOverrides(List.of(s.trim()));
        }

        // plugins
        Object pluginsObj = rootMap.get("plugins");
        if (pluginsObj instanceof List<?> list) {
            List<DevConfig.PluginEntry> entries = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> pMap)) {
                    throw new IllegalArgumentException("Each entry under 'plugins' must be a YAML mapping");
                }
                DevConfig.PluginEntry entry = new DevConfig.PluginEntry();
                entry.setId(asString(pMap.get("id")));
                entry.setPath(asString(pMap.get("path")));
                entry.setSource(asString(pMap.get("source")));
                entry.setOutputDir(asString(pMap.get("outputDir")));
                Integer sl = asInt(pMap.get("startLevel"));
                if (sl != null) {
                    entry.setStartLevel(sl);
                }
                Boolean autoStart = asBoolean(pMap.get("autoStart"));
                if (autoStart != null) {
                    entry.setAutoStart(autoStart);
                }
                if (!entry.isLocalPath() && !entry.isP2Source()) {
                    throw new IllegalArgumentException(
                            "Plugin entry '" + entry.getId() + "' must specify either 'path' or 'source'");
                }
                entries.add(entry);
            }
            config.setPlugins(entries);
        }

        // env
        Object envObj = rootMap.get("env");
        if (envObj instanceof Map<?, ?> envMap) {
            Map<String, String> env = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : envMap.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    env.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
            config.setEnv(env);
        }

        return config;
    }

    /**
     * Resolves the iDempiere product directory, working directory, {@code bundles.info}, {@code config.ini},
     * and Equinox launcher JAR from {@link DevConfig}.
     */
    public ResolvedRuntime resolveRuntime(DevConfig config) throws IOException {
        DevConfig.RuntimeConfig rt = config.getRuntime();
        if (rt.getIdempiere() == null || rt.getIdempiere().isBlank()) {
            throw new IllegalArgumentException("runtime.idempiere must be set in " + config.getConfigFile());
        }
        Path idempiereRoot = config.resolvePath(rt.getIdempiere());
        if (!Files.isDirectory(idempiereRoot)) {
            throw new IOException("runtime.idempiere directory does not exist: " + idempiereRoot);
        }

        Path productDir;
        if (rt.getProductDir() != null && !rt.getProductDir().isBlank()) {
            productDir = config.resolvePath(rt.getProductDir());
        } else {
            productDir = detectProductDir(idempiereRoot);
        }

        if (productDir == null || !Files.isDirectory(productDir)) {
            throw new IOException("Could not find built iDempiere server product under " + idempiereRoot
                    + ". Run './mvnw verify' in iDempiere core or set runtime.productDir.");
        }

        Path bundlesInfo = productDir.resolve(BUNDLES_INFO_REL);
        if (!Files.isRegularFile(bundlesInfo)) {
            throw new IOException("bundles.info not found at " + bundlesInfo);
        }

        Path configIni = productDir.resolve(CONFIG_INI_REL);
        if (!Files.isRegularFile(configIni)) {
            throw new IOException("config.ini not found at " + configIni);
        }

        Path launcherJar = findLauncherJar(productDir);
        if (launcherJar == null) {
            throw new IOException("org.eclipse.equinox.launcher_*.jar not found under " + productDir.resolve("plugins"));
        }

        Path workDir;
        if (rt.getWorkDir() != null && !rt.getWorkDir().isBlank()) {
            workDir = config.resolvePath(rt.getWorkDir());
        } else if (Files.isDirectory(idempiereRoot.resolve("jettyhome"))
                || Files.isRegularFile(idempiereRoot.resolve("idempiere.properties"))) {
            workDir = idempiereRoot;
        } else {
            workDir = productDir;
        }

        Path p2Repo = idempiereRoot.resolve("org.idempiere.p2/target/repository");
        if (!Files.isDirectory(p2Repo)) {
            p2Repo = null;
        }

        return new ResolvedRuntime(idempiereRoot, productDir, workDir, bundlesInfo, configIni, launcherJar, p2Repo);
    }

    /**
     * Resolves declared {@code coreOverrides} (supporting {@code auto} to detect git-modified bundle modules).
     */
    public List<Path> resolveCoreOverridePaths(DevConfig config, Path idempiereRoot) {
        Set<Path> result = new LinkedHashSet<>();
        for (String override : config.getCoreOverrides()) {
            if ("auto".equalsIgnoreCase(override.trim())) {
                result.addAll(detectDirtyCoreBundles(idempiereRoot));
            } else {
                Path candidate = idempiereRoot.resolve(override.trim()).normalize();
                if (Files.isRegularFile(candidate.resolve("META-INF/MANIFEST.MF"))) {
                    result.add(candidate);
                }
            }
        }
        return new ArrayList<>(result);
    }

    /**
     * Uses {@code git status --porcelain} in {@code idempiereRoot} to locate modified core OSGi bundle modules.
     */
    public List<Path> detectDirtyCoreBundles(Path idempiereRoot) {
        if (processRunner == null || !Files.exists(idempiereRoot.resolve(".git"))) {
            return List.of();
        }
        ProcessRunner.RunResult res = processRunner.runInDirWithTimeout(
                idempiereRoot, 15, "git", "status", "--porcelain");
        if (!res.isSuccess() || res.output() == null || res.output().isBlank()) {
            return List.of();
        }
        Set<Path> modules = new LinkedHashSet<>();
        for (String line : res.output().split("\\R")) {
            if (line.length() < 4) {
                continue;
            }
            String relPath = line.substring(3).trim();
            int arrow = relPath.indexOf(" -> ");
            if (arrow >= 0) {
                relPath = relPath.substring(arrow + 4).trim();
            }
            if (relPath.startsWith("\"") && relPath.endsWith("\"") && relPath.length() >= 2) {
                relPath = relPath.substring(1, relPath.length() - 1);
            }
            int slash = relPath.indexOf('/');
            if (slash > 0) {
                String topDir = relPath.substring(0, slash);
                Path moduleDir = idempiereRoot.resolve(topDir);
                if (Files.isRegularFile(moduleDir.resolve("META-INF/MANIFEST.MF"))) {
                    modules.add(moduleDir.toAbsolutePath().normalize());
                }
            }
        }
        return new ArrayList<>(modules);
    }

    /**
     * Resolves a {@code p2:file://...} or plain directory source string to a local directory path.
     */
    public Path resolveP2RepositoryPath(DevConfig config, String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        String trimmed = source.trim();
        if (trimmed.startsWith("p2:")) {
            trimmed = trimmed.substring(3);
        }
        if (trimmed.startsWith("file://")) {
            String after = trimmed.substring("file://".length());
            // Support relative paths after file:// such as p2:file://../idempiere-rest/...
            if (after.startsWith("/")) {
                return Path.of(after).normalize();
            }
            return config.resolvePath(after);
        }
        if (trimmed.startsWith("file:")) {
            String after = trimmed.substring("file:".length());
            return config.resolvePath(after);
        }
        return config.resolvePath(trimmed);
    }

    Path detectProductDir(Path idempiereRoot) throws IOException {
        // Case 1: idempiereRoot is already a built server product directory
        if (Files.isRegularFile(idempiereRoot.resolve(BUNDLES_INFO_REL))) {
            return idempiereRoot;
        }
        // Case 2: Standard Tycho build output inside an iDempiere core checkout
        Path productsBase = idempiereRoot.resolve(PRODUCT_REL_PREFIX);
        if (!Files.isDirectory(productsBase)) {
            return null;
        }

        // Prefer matching current OS/WS/ARCH
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String eclipseArch = (arch.contains("aarch64") || arch.contains("arm64")) ? "aarch64" : "x86_64";
        List<String> preferred = new ArrayList<>();
        if (os.contains("linux")) {
            preferred.add("linux/gtk/" + eclipseArch);
            preferred.add("linux/gtk/x86_64");
        } else if (os.contains("mac")) {
            preferred.add("macosx/cocoa/" + eclipseArch);
            preferred.add("macosx/cocoa/aarch64");
            preferred.add("macosx/cocoa/x86_64");
        } else if (os.contains("win")) {
            preferred.add("win32/win32/" + eclipseArch);
            preferred.add("win32/win32/x86_64");
        }

        for (String rel : preferred) {
            Path candidate = productsBase.resolve(rel);
            if (Files.isRegularFile(candidate.resolve(BUNDLES_INFO_REL))) {
                return candidate;
            }
        }

        // Fallback: search up to depth 4 for any built platform product
        try (Stream<Path> stream = Files.walk(productsBase, 4)) {
            return stream
                    .filter(Files::isDirectory)
                    .filter(dir -> Files.isRegularFile(dir.resolve(BUNDLES_INFO_REL)))
                    .findFirst()
                    .orElse(null);
        }
    }

    private Path findLauncherJar(Path productDir) throws IOException {
        Path pluginsDir = productDir.resolve("plugins");
        if (!Files.isDirectory(pluginsDir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(pluginsDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("org.eclipse.equinox.launcher_") && name.endsWith(".jar");
                    })
                    .findFirst()
                    .orElse(null);
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static Integer asInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        return Integer.parseInt(String.valueOf(value).trim());
    }

    private static Boolean asBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(value).trim());
    }
}
