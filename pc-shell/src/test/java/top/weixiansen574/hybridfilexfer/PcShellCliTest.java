package top.weixiansen574.hybridfilexfer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import top.weixiansen574.hybridfilexfer.core.ipc.IpcDtos;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcJson;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcMethods;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcPayloads;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcResponse;
import top.weixiansen574.hybridfilexfer.pc.engine.PcEngineRuntime;
import top.weixiansen574.hybridfilexfer.pc.engine.adb.AdbManager;
import top.weixiansen574.hybridfilexfer.pc.engine.ipc.JsonRpcDispatcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PcShellCliTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testLegacyArgumentsRemainFullyCompatible() throws Exception {
        CliOptions adbOpts = CliOptions.parse(new String[]{"-c", "adb", "-s", "3B15B100P8E00000", "-d", "D:\\Transfer"});
        assertEquals("adb", adbOpts.connect);
        assertEquals("3B15B100P8E00000", adbOpts.device);
        assertEquals("D:\\Transfer", adbOpts.homeDir);
        assertFalse(adbOpts.adbLegacy);
        assertNull(adbOpts.adbPath);
        assertNull(adbOpts.adbStreams);

        CliOptions ipOpts = CliOptions.parse(new String[]{"--connect=10.94.81.247", "--dir=/tmp"});
        assertEquals("10.94.81.247", ipOpts.connect);
        assertEquals("/tmp", ipOpts.homeDir);

        CliOptions versionOpts = CliOptions.parse(new String[]{"-v"});
        assertTrue(versionOpts.showVersion);

        CliOptions helpOpts = CliOptions.parse(new String[]{"--help"});
        assertTrue(helpOpts.showHelp);

        CliOptions emptyOpts = CliOptions.parse(new String[0]);
        assertTrue(emptyOpts.emptyArgs);
    }

    @Test
    public void testM2AdbTurboOptionsAndConfigMapping() throws Exception {
        CliOptions opts = CliOptions.parse(new String[]{
                "-c", "adb",
                "--adb-path", "C:\\Tools\\platform-tools\\adb.exe",
                "--adb-legacy",
                "--adb-streams=4",
                "--no-auto-bind"
        });
        assertEquals("adb", opts.connect);
        assertEquals("C:\\Tools\\platform-tools\\adb.exe", opts.adbPath);
        assertTrue(opts.adbLegacy);
        assertEquals(Integer.valueOf(4), opts.adbStreams);
        assertTrue(opts.disableAutoBind);

        AdbManager.AdbConfig adbConfig = Main.buildAdbConfig(opts);
        assertEquals("C:\\Tools\\platform-tools\\adb.exe", adbConfig.explicitAdbPath);
        assertTrue(adbConfig.adbLegacy);
        assertEquals(Integer.valueOf(4), adbConfig.overrideStreams);
    }

    @Test
    public void testInvalidOptionsRejected() {
        try {
            CliOptions.parse(new String[]{"--unknown-flag"});
            fail("Expected ParseException for unknown option");
        } catch (CliOptions.ParseException expected) {
            assertEquals("unknown_option", expected.messageKey);
        }

        try {
            CliOptions.parse(new String[]{"-c", "adb", "--adb-streams", "0"});
            fail("Expected ParseException for out-of-range --adb-streams");
        } catch (CliOptions.ParseException expected) {
            assertEquals("invalid_argument", expected.messageKey);
        }

        try {
            CliOptions.parse(new String[]{"-c", "adb", "--adb-streams=9"});
            fail("Expected ParseException for --adb-streams > 8");
        } catch (CliOptions.ParseException expected) {
            assertEquals("invalid_argument", expected.messageKey);
        }
    }

    @Test
    public void testShellDelegatesHomeDirResolutionAndCommandsStrictlyThroughJsonRpcDispatcher() throws Exception {
        File missingDir = new File(tempFolder.getRoot(), "engine_owned_dir");
        assertFalse(missingDir.exists());

        CliOptions opts = CliOptions.parse(new String[]{"-c", "127.0.0.1", "-d", missingDir.getAbsolutePath()});
        IpcPayloads.SessionConnectParams params = Main.buildDirectConnectParams(opts);
        assertEquals(missingDir.getAbsolutePath(), params.homeDir);
        assertFalse("pc-shell MUST NOT create directories directly; engine owns filesystem resolution",
                missingDir.exists());

        PcEngineRuntime.EngineConfig cfg = new PcEngineRuntime.EngineConfig();
        cfg.enableMdns = false;
        cfg.trustedPeersPath = tempFolder.newFolder("cli_tp").toPath().resolve("trusted_peers.json");
        try (PcEngineRuntime runtime = new PcEngineRuntime(cfg)) {
            JsonRpcDispatcher dispatcher = new JsonRpcDispatcher(runtime, null);
            JsonRpcResponse snapResp = Main.dispatchIpc(dispatcher, IpcMethods.ENGINE_GET_SNAPSHOT, null);
            assertTrue(snapResp.isSuccess());
            IpcDtos.EngineSnapshot snap = IpcJson.fromJson(snapResp.result, IpcDtos.EngineSnapshot.class);
            assertNotNull(snap);
            assertEquals("pc", snap.engineRole);
            assertEquals(Integer.valueOf(2), snap.ipcSchemaVersion);

            // Engine still resolves & creates missing target directory cleanly
            String resolved = runtime.resolveEffectiveHomeDir(missingDir.getAbsolutePath());
            assertTrue(missingDir.isDirectory());
            assertEquals(missingDir.getAbsolutePath(), resolved);

            File regularFile = tempFolder.newFile("not_a_dir.txt");
            assertEquals("/", runtime.resolveEffectiveHomeDir(regularFile.getAbsolutePath()));
        }
    }

    @Test
    public void testPcShellMainHasZeroDirectRuntimeBusinessOrFilesystemBypass() throws Exception {
        Path mainSrc = Paths.get("src", "main", "java",
                "top", "weixiansen574", "hybridfilexfer", "Main.java");
        assertTrue("Expected pc-shell Main.java at " + mainSrc.toAbsolutePath(), Files.isRegularFile(mainSrc));
        String source = Files.readString(mainSrc, StandardCharsets.UTF_8);
        assertFalse("pc-shell must not call runtime.connect directly", source.contains("runtime.connect("));
        assertFalse("pc-shell must not call runtime.getSnapshot directly", source.contains("runtime.getSnapshot("));
        assertFalse("pc-shell must not call runtime.startQrPairing directly", source.contains("runtime.startQrPairing("));
        assertFalse("pc-shell must not create directories directly", source.contains(".mkdirs("));
        assertTrue("pc-shell must route commands through JsonRpcDispatcher", source.contains("JsonRpcDispatcher"));
    }

    @Test
    public void testM4ZeroConfigOptionsAndAntiCropWinToastXml() throws Exception {
        CliOptions pairOpts = CliOptions.parse(new String[]{"--pair", "--no-toast"});
        assertTrue(pairOpts.pairMode);
        assertTrue(pairOpts.noToast);
        assertFalse(pairOpts.autoMode);

        CliOptions autoOpts = CliOptions.parse(new String[]{"--auto"});
        assertTrue(autoOpts.autoMode);
        assertFalse(autoOpts.pairMode);

        File fakePng = tempFolder.newFile("pair_test1234.png");
        String xml = WinToastFallback.buildQrToastXml(
                fakePng.getAbsolutePath(), "OMEN-8-Plus",
                java.util.Arrays.asList("10.94.81.203", "192.168.50.236"), 120);
        assertFalse("Win11 Toast XML MUST NEVER use placement=\"hero\" (crops QR codes!)",
                xml.toLowerCase().contains("placement=\"hero\""));
        assertTrue("Win11 Toast XML must use ToastGeneric template",
                xml.contains("template=\"ToastGeneric\""));
        assertTrue("Win11 Toast XML must use inline hint-crop=\"none\"",
                xml.contains("hint-crop=\"none\""));
        assertTrue("Win11 Toast XML must reference file:/// URI",
                xml.contains("src=\"file:///"));
    }
}
