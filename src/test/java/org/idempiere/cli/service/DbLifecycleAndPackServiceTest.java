package org.idempiere.cli.service;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.idempiere.cli.commands.IdeCommand;
import org.idempiere.cli.model.DbConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class DbLifecycleAndPackServiceTest {

    @Inject
    DbLifecycleService dbLifecycleService;

    @Inject
    PackService packService;

    @Test
    void testDbConfigAndSnapshotCommandSafety(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("idempiereEnv.properties"), """
                ADEMPIERE_DB_SERVER=127.0.0.1
                ADEMPIERE_DB_PORT=5433
                ADEMPIERE_DB_NAME=idempiere_dev
                ADEMPIERE_DB_USER=adempiere
                ADEMPIERE_DB_PASSWORD=super-secret-value
                """, StandardCharsets.UTF_8);

        DbConfig db = dbLifecycleService.resolveDbConfig(tempDir, null, null, null, null, null);
        assertEquals("127.0.0.1", db.host());
        assertEquals(5433, db.port());
        assertEquals("idempiere_dev", db.name());
        assertEquals("adempiere", db.user());

        // Snapshot name validation blocks traversal
        assertEquals("clean-base", DbLifecycleService.validateSnapshotName("clean-base.dump"));
        assertThrows(IllegalArgumentException.class, () -> DbLifecycleService.validateSnapshotName("../evil"));
        assertThrows(IllegalArgumentException.class, () -> DbLifecycleService.validateSnapshotName("bad/name"));

        // Password must never appear in command-line arguments
        Path outDump = tempDir.resolve("snaps/clean-base.dump");
        List<String> snapCmd = dbLifecycleService.buildSnapshotCommand(db, outDump, null);
        assertFalse(String.join(" ", snapCmd).contains("super-secret-value"));
        assertTrue(snapCmd.contains("pg_dump"));

        List<String> dockerRestoreCmd = dbLifecycleService.buildRestoreCommand(db, outDump, "idempiere-pg");
        assertTrue(dockerRestoreCmd.contains("docker"));
        assertTrue(dockerRestoreCmd.contains("pg_restore"));
        assertFalse(String.join(" ", dockerRestoreCmd).contains("super-secret-value"));

        // RUN_SyncDBDev.sh detection
        Files.writeString(tempDir.resolve("RUN_SyncDBDev.sh"), "#!/bin/bash\n", StandardCharsets.UTF_8);
        List<String> migrateCmd = dbLifecycleService.buildMigrateCommand(tempDir, null, List.of());
        assertTrue(String.join(" ", migrateCmd).contains("RUN_SyncDBDev.sh"));
    }

    @Test
    void testPackNormalizeBuildDiffAndApply(@TempDir Path tempDir) throws Exception {
        String packXmlV1 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <idempiere Version="1.0.0" Name="MyPack" Client="0-SYSTEM-System" UpdateDate="2026-01-01">
                  <AD_Element type="table">
                    <ColumnName>My_Custom_Field</ColumnName>
                    <Name>My Custom Field</Name>
                    <Created>2026-01-01 00:00:00</Created>
                    <Updated>2026-01-01 00:00:00</Updated>
                    <CreatedBy>100</CreatedBy>
                    <UpdatedBy>100</UpdatedBy>
                    <AD_Package_Exp_ID>1000001</AD_Package_Exp_ID>
                  </AD_Element>
                </idempiere>
                """;
        String packXmlV1DifferentTimestamps = """
                <?xml version="1.0" encoding="UTF-8"?>
                <idempiere Client="0-SYSTEM-System" Name="MyPack" Version="1.0.0" UpdateDate="2026-12-26">
                  <AD_Element type="table">
                    <ColumnName>My_Custom_Field</ColumnName>
                    <Name>My Custom Field</Name>
                    <Created>2026-12-26 11:22:33</Created>
                    <Updated>2026-12-26 11:22:33</Updated>
                    <CreatedBy>0</CreatedBy>
                    <UpdatedBy>0</UpdatedBy>
                    <AD_Package_Exp_ID>9999999</AD_Package_Exp_ID>
                  </AD_Element>
                </idempiere>
                """;
        String packXmlV2 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <idempiere Name="MyPack" Version="1.1.0" Client="0-SYSTEM-System">
                  <AD_Element type="table">
                    <ColumnName>My_Custom_Field</ColumnName>
                    <Name>Renamed Custom Field</Name>
                  </AD_Element>
                </idempiere>
                """;

        Path zip1 = createTwoPackZip(tempDir.resolve("MyPack_v1.zip"), "MyPack", packXmlV1);
        Path zip1Alt = createTwoPackZip(tempDir.resolve("MyPack_v1_alt.zip"), "MyPack", packXmlV1DifferentTimestamps);
        Path xml2 = tempDir.resolve("PackOut_v2.xml");
        Files.writeString(xml2, packXmlV2, StandardCharsets.UTF_8);

        // 1. Normalize strips volatile elements/attributes and extracts targetClientId
        Path normalizedDir = tempDir.resolve("2pack/MyPack");
        PackService.NormalizeResult norm = packService.normalize(zip1, normalizedDir);
        assertEquals("MyPack", norm.metadata().packageName());
        assertEquals("0", norm.metadata().targetClientId());
        String normXml = Files.readString(norm.normalizedXmlPath(), StandardCharsets.UTF_8);
        assertFalse(normXml.contains("<Created>"));
        assertFalse(normXml.contains("UpdateDate="));
        assertFalse(normXml.contains("AD_Package_Exp_ID"));
        assertTrue(normXml.contains("<ColumnName>My_Custom_Field</ColumnName>"));

        // 2. Diff ignores volatile timestamps/attribute order, detects real AD changes
        assertEquals("", packService.diff(zip1, zip1Alt));
        String realDiff = packService.diff(zip1, xml2);
        assertTrue(realDiff.contains("-     <Name>My Custom Field</Name>"));
        assertTrue(realDiff.contains("+     <Name>Renamed Custom Field</Name>"));

        // 3. Build creates valid <pkg>/dict/PackOut.xml archive
        Path rebuiltZip = packService.buildArchive(normalizedDir, tempDir.resolve("rebuilt.zip"));
        try (ZipFile zf = new ZipFile(rebuiltZip.toFile())) {
            assertNotNull(zf.getEntry("MyPack/dict/PackOut.xml"));
        }
        assertEquals("0", packService.inspectArchive(rebuiltZip).targetClientId());

        // 4. Apply executes full REST PackIn workflow against mock server
        AtomicBoolean uploadedAttachment = new AtomicBoolean(false);
        AtomicReference<String> packinPayload = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/tokens", ex -> {
            if ("POST".equals(ex.getRequestMethod())) {
                sendJson(ex, 200, "{\"clients\":[{\"id\":0,\"name\":\"System\"}],\"token\":\"step1\"}");
            } else {
                sendJson(ex, 200, "{\"token\":\"scoped-system-jwt\"}");
            }
        });
        server.createContext("/api/v1/auth/roles", ex ->
                sendJson(ex, 200, "{\"roles\":[{\"id\":0,\"name\":\"System Administrator\"}]}"));
        server.createContext("/api/v1/models/AD_Package_Imp_Proc", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/attachments")) {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                uploadedAttachment.set(body.contains("\"data\"") && body.contains("MyPack.zip"));
                sendJson(ex, 200, "{\"status\":\"ok\"}");
            } else {
                sendJson(ex, 201, "{\"id\":1000042}");
            }
        });
        server.createContext("/api/v1/processes/packin", ex -> {
            packinPayload.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, "{\"isError\":false,\"summary\":\"Processed=1, Un-Resolved=0\"}");
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            PackService.ApplyResult applyResult = packService.apply(
                    normalizedDir, baseUrl, "SuperUser", "System", null, null, null,
                    false, true, "IDEMPIERE-9999 test", false);

            assertEquals(1000042, applyResult.recordId());
            assertEquals("0", applyResult.targetClientId());
            assertFalse(applyResult.isError());
            assertTrue(applyResult.summary().contains("Processed=1"));
            assertTrue(uploadedAttachment.get());
            assertTrue(packinPayload.get().contains("\"record-id\":1000042"));
            assertTrue(packinPayload.get().contains("\"logMigrationScript\":true"));
        } finally {
            server.stop(0);
        }

        // 5. AI rules template sanity check
        String agentsMd = IdeCommand.AiInitSubcommand.renderAgentsMd("org.idempiere.mcp.server", true);
        assertTrue(agentsMd.contains("idempiere-cli dev --debug --watch"));
        assertTrue(agentsMd.contains("idempiere-cli pack normalize"));
        assertTrue(agentsMd.contains("idempiere-cli db snapshot"));
    }

    private static Path createTwoPackZip(Path zipPath, String pkgName, String xml) throws IOException {
        try (OutputStream fos = Files.newOutputStream(zipPath);
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            zos.putNextEntry(new ZipEntry(pkgName + "/dict/PackOut.xml"));
            zos.write(xml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return zipPath;
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
