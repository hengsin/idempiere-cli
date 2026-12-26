package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DbConfig;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.check.DockerCheck;
import org.idempiere.cli.util.CliDefaults;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Provides local database lifecycle helpers: wrapping {@code RUN_SyncDBDev.sh} for SQL migrations
 * and fast PostgreSQL {@code pg_dump}/{@code pg_restore} snapshots for local development and agentic testing.
 */
@ApplicationScoped
public class DbLifecycleService {

    private static final Pattern SAFE_SNAPSHOT_NAME = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    @Inject
    DevConfigService devConfigService;

    @Inject
    ProcessRunner processRunner;

    public record SnapshotInfo(String name, Path file, long sizeBytes, Instant modifiedAt) {
    }

    /**
     * Resolves the iDempiere working directory containing {@code RUN_SyncDBDev.sh} / {@code idempiereEnv.properties}.
     */
    public Optional<Path> resolveIdempiereDir(Path explicitDir, Path configPath) {
        if (explicitDir != null) {
            Path norm = explicitDir.toAbsolutePath().normalize();
            return Files.isDirectory(norm) ? Optional.of(norm) : Optional.empty();
        }
        try {
            Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
            if (found.isPresent()) {
                DevConfig config = devConfigService.load(found.get());
                DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(config);
                return Optional.of(runtime.workDir());
            }
        } catch (Exception ignored) {
            // fall back to current directory
        }
        Path cwd = Path.of(".").toAbsolutePath().normalize();
        if (Files.isRegularFile(cwd.resolve("RUN_SyncDBDev.sh"))
                || Files.isRegularFile(cwd.resolve("idempiereEnv.properties"))) {
            return Optional.of(cwd);
        }
        return Optional.empty();
    }

    /**
     * Resolves snapshot storage directory: explicit path, else {@code <configDir>/.idp/snapshots},
     * else {@code ~/.idempiere-cli/snapshots}.
     */
    public Path resolveSnapshotDir(Path explicitDir, Path configPath) {
        if (explicitDir != null) {
            return explicitDir.toAbsolutePath().normalize();
        }
        Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
        if (found.isPresent()) {
            return found.get().toAbsolutePath().normalize().getParent().resolve(".idp").resolve("snapshots");
        }
        return Path.of(System.getProperty("user.home"), ".idempiere-cli", "snapshots");
    }

    /**
     * Resolves PostgreSQL connection details from {@code idempiereEnv.properties} (when available)
     * with explicit CLI flag overrides. Passwords are never logged.
     */
    public DbConfig resolveDbConfig(
            Path idempiereDir,
            String hostOverride,
            Integer portOverride,
            String dbNameOverride,
            String userOverride,
            String passwordOverride
    ) {
        String host = CliDefaults.DB_HOST;
        int port = CliDefaults.DB_PORT;
        String dbName = CliDefaults.DB_NAME;
        String user = CliDefaults.DB_USER;
        String password = CliDefaults.DB_PASSWORD;

        if (idempiereDir != null) {
            Path envProps = idempiereDir.resolve("idempiereEnv.properties");
            if (Files.isRegularFile(envProps)) {
                Properties props = new Properties();
                try (var reader = Files.newBufferedReader(envProps)) {
                    props.load(reader);
                    host = props.getProperty("ADEMPIERE_DB_SERVER", host);
                    port = Integer.parseInt(props.getProperty("ADEMPIERE_DB_PORT", String.valueOf(port)).trim());
                    dbName = props.getProperty("ADEMPIERE_DB_NAME", dbName);
                    user = props.getProperty("ADEMPIERE_DB_USER", user);
                    password = props.getProperty("ADEMPIERE_DB_PASSWORD", password);
                } catch (Exception ignored) {
                    // keep defaults
                }
            }
        }

        if (hostOverride != null && !hostOverride.isBlank()) {
            host = hostOverride.trim();
        }
        if (portOverride != null && portOverride > 0) {
            port = portOverride;
        }
        if (dbNameOverride != null && !dbNameOverride.isBlank()) {
            dbName = dbNameOverride.trim();
        }
        if (userOverride != null && !userOverride.isBlank()) {
            user = userOverride.trim();
        }
        if (passwordOverride != null && !passwordOverride.isBlank()) {
            password = passwordOverride;
        }
        return new DbConfig(host, port, dbName, user, password);
    }

    /**
     * Builds the command line to execute {@code RUN_SyncDBDev.sh} (or {@code utils/RUN_SyncDB.sh}).
     */
    public List<String> buildMigrateCommand(Path idempiereDir, Path propFile, List<Path> migrationFolders) throws IOException {
        Path script = idempiereDir.resolve(IS_WINDOWS ? "RUN_SyncDBDev.bat" : "RUN_SyncDBDev.sh");
        if (!Files.isRegularFile(script)) {
            script = idempiereDir.resolve(IS_WINDOWS ? "utils/RUN_SyncDB.bat" : "utils/RUN_SyncDB.sh");
        }
        if (!Files.isRegularFile(script)) {
            throw new IOException("Migration script RUN_SyncDBDev.sh not found in " + idempiereDir);
        }
        List<String> cmd = new ArrayList<>();
        if (!IS_WINDOWS) {
            cmd.add("bash");
        }
        cmd.add(script.toAbsolutePath().toString());
        if (propFile != null) {
            cmd.add(propFile.toAbsolutePath().normalize().toString());
        }
        if (migrationFolders != null) {
            for (Path folder : migrationFolders) {
                cmd.add(folder.toAbsolutePath().normalize().toString());
            }
        }
        return cmd;
    }

    public int runMigrate(Path idempiereDir, Path propFile, List<Path> migrationFolders, boolean dryRun) throws IOException {
        List<String> cmd = buildMigrateCommand(idempiereDir, propFile, migrationFolders);
        if (dryRun) {
            System.out.println("WorkDir: " + idempiereDir);
            System.out.println("Command: " + String.join(" ", cmd));
            return 0;
        }
        return processRunner.runLiveInDirWithTimeout(
                idempiereDir, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
    }

    /**
     * Validates a snapshot name to prevent directory traversal or invalid filename characters.
     */
    public static String validateSnapshotName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Snapshot name is required.");
        }
        String trimmed = name.trim();
        if (trimmed.endsWith(".dump")) {
            trimmed = trimmed.substring(0, trimmed.length() - ".dump".length());
        }
        if (trimmed.isEmpty() || trimmed.equals(".") || trimmed.equals("..") || !SAFE_SNAPSHOT_NAME.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid snapshot name '" + name
                    + "'. Use only letters, digits, dots, underscores, and hyphens.");
        }
        return trimmed;
    }

    public List<String> buildSnapshotCommand(DbConfig db, Path outFile, String dockerContainer) {
        List<String> cmd = new ArrayList<>();
        if (dockerContainer != null && !dockerContainer.isBlank()) {
            cmd.add(DockerCheck.resolveDockerCommand(processRunner));
            cmd.add("exec");
            cmd.add("-e");
            cmd.add("PGPASSWORD");
            cmd.add(dockerContainer.trim());
            cmd.add("pg_dump");
            cmd.add("-Fc");
            cmd.add("-U");
            cmd.add(db.user());
            cmd.add(db.name());
        } else {
            cmd.add("pg_dump");
            cmd.add("-Fc");
            cmd.add("-h");
            cmd.add(db.host());
            cmd.add("-p");
            cmd.add(String.valueOf(db.port()));
            cmd.add("-U");
            cmd.add(db.user());
            cmd.add("-f");
            cmd.add(outFile.toAbsolutePath().toString());
            cmd.add(db.name());
        }
        return cmd;
    }

    public List<String> buildRestoreCommand(DbConfig db, Path dumpFile, String dockerContainer) {
        List<String> cmd = new ArrayList<>();
        if (dockerContainer != null && !dockerContainer.isBlank()) {
            cmd.add(DockerCheck.resolveDockerCommand(processRunner));
            cmd.add("exec");
            cmd.add("-i");
            cmd.add("-e");
            cmd.add("PGPASSWORD");
            cmd.add(dockerContainer.trim());
            cmd.add("pg_restore");
            cmd.add("--clean");
            cmd.add("--if-exists");
            cmd.add("--no-owner");
            cmd.add("--no-privileges");
            cmd.add("-U");
            cmd.add(db.user());
            cmd.add("-d");
            cmd.add(db.name());
        } else {
            cmd.add("pg_restore");
            cmd.add("--clean");
            cmd.add("--if-exists");
            cmd.add("--no-owner");
            cmd.add("--no-privileges");
            cmd.add("-h");
            cmd.add(db.host());
            cmd.add("-p");
            cmd.add(String.valueOf(db.port()));
            cmd.add("-U");
            cmd.add(db.user());
            cmd.add("-d");
            cmd.add(db.name());
            cmd.add(dumpFile.toAbsolutePath().toString());
        }
        return cmd;
    }

    /**
     * Creates a compressed PostgreSQL custom-format snapshot ({@code .dump}).
     */
    public Path createSnapshot(
            DbConfig db,
            Path snapshotDir,
            String rawName,
            String dockerContainer,
            boolean dryRun
    ) throws IOException, InterruptedException {
        String name = validateSnapshotName(rawName);
        Files.createDirectories(snapshotDir);
        Path outFile = snapshotDir.resolve(name + ".dump").toAbsolutePath().normalize();
        List<String> cmd = buildSnapshotCommand(db, outFile, dockerContainer);

        if (dryRun) {
            System.out.println("Snapshot file: " + outFile);
            System.out.println("Command:       " + String.join(" ", cmd));
            return outFile;
        }

        Map<String, String> env = new LinkedHashMap<>();
        if (db.password() != null) {
            env.put("PGPASSWORD", db.password());
        }

        if (dockerContainer != null && !dockerContainer.isBlank()) {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().putAll(env);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process process = pb.start();
            try (InputStream in = process.getInputStream();
                 OutputStream out = Files.newOutputStream(outFile)) {
                in.transferTo(out);
            }
            int exit = process.waitFor();
            if (exit != 0) {
                Files.deleteIfExists(outFile);
                throw new IOException("pg_dump via docker failed with exit code " + exit);
            }
        } else {
            int exit = processRunner.runLiveInDirWithTimeout(
                    null, env, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            if (exit != 0) {
                Files.deleteIfExists(outFile);
                throw new IOException("pg_dump failed with exit code " + exit);
            }
        }
        return outFile;
    }

    /**
     * Restores a PostgreSQL custom-format snapshot ({@code .dump}) into the target database.
     */
    public void restoreSnapshot(
            DbConfig db,
            Path snapshotDir,
            String rawName,
            String dockerContainer,
            boolean dryRun
    ) throws IOException, InterruptedException {
        String name = validateSnapshotName(rawName);
        Path dumpFile = snapshotDir.resolve(name + ".dump").toAbsolutePath().normalize();
        if (!Files.isRegularFile(dumpFile)) {
            throw new IOException("Snapshot not found: " + dumpFile);
        }

        List<String> cmd = buildRestoreCommand(db, dumpFile, dockerContainer);
        if (dryRun) {
            System.out.println("Snapshot file: " + dumpFile);
            System.out.println("Command:       " + String.join(" ", cmd));
            return;
        }

        Map<String, String> env = new LinkedHashMap<>();
        if (db.password() != null) {
            env.put("PGPASSWORD", db.password());
        }

        if (dockerContainer != null && !dockerContainer.isBlank()) {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().putAll(env);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process process = pb.start();
            try (InputStream in = Files.newInputStream(dumpFile);
                 OutputStream out = process.getOutputStream()) {
                in.transferTo(out);
            }
            int exit = process.waitFor();
            if (exit != 0) {
                throw new IOException("pg_restore via docker failed with exit code " + exit);
            }
        } else {
            int exit = processRunner.runLiveInDirWithTimeout(
                    null, env, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            if (exit != 0) {
                throw new IOException("pg_restore failed with exit code " + exit);
            }
        }
    }

    /**
     * Lists saved snapshots sorted newest first.
     */
    public List<SnapshotInfo> listSnapshots(Path snapshotDir) throws IOException {
        if (!Files.isDirectory(snapshotDir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(snapshotDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".dump"))
                    .map(p -> {
                        try {
                            String fname = p.getFileName().toString();
                            String name = fname.substring(0, fname.length() - ".dump".length());
                            return new SnapshotInfo(name, p, Files.size(p), Files.getLastModifiedTime(p).toInstant());
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .filter(info -> info != null)
                    .sorted(Comparator.comparing(SnapshotInfo::modifiedAt).reversed())
                    .toList();
        }
    }
}
