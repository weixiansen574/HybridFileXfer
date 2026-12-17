package top.weixiansen574.hybridfilexfer.pc.engine;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2ContractEngine;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2Dtos;

/**
 * OS-backed PC known-folder resolver ({@code HOME_OVERRIDE}, {@code DESKTOP}, {@code DOWNLOADS})
 * owned exclusively by the PC engine backend so shells never hard-code localized directory paths.
 */
public final class PcKnownFolders implements IpcV2ContractEngine.KnownFolderProvider {

    private static volatile String cachedWindowsDesktop;
    private static volatile String cachedWindowsDownloads;
    private static volatile boolean windowsRegistryProbed = false;

    @Override
    public List<IpcV2Dtos.QuickPath> resolveLocalKnownFolders(String ownerDeviceId, String effectiveHomeDir) {
        List<IpcV2Dtos.QuickPath> out = new ArrayList<>();
        if (effectiveHomeDir != null && !effectiveHomeDir.trim().isEmpty() && !"/".equals(effectiveHomeDir.trim())) {
            File homeFile = new File(effectiveHomeDir.trim());
            out.add(buildEntry(
                    "local:home_override",
                    "HOME_OVERRIDE",
                    ownerDeviceId,
                    "quick_path.home_override",
                    homeFile));
        }

        File desktop = resolveDesktopDir();
        if (desktop != null) {
            out.add(buildEntry("local:desktop", "DESKTOP", ownerDeviceId, "quick_path.desktop", desktop));
        }
        File downloads = resolveDownloadsDir();
        if (downloads != null) {
            out.add(buildEntry("local:downloads", "DOWNLOADS", ownerDeviceId, "quick_path.downloads", downloads));
        }
        return out;
    }

    private static IpcV2Dtos.QuickPath buildEntry(String id,
                                                  String kind,
                                                  String ownerDeviceId,
                                                  String labelKey,
                                                  File dir) {
        IpcV2Dtos.QuickPath qp = new IpcV2Dtos.QuickPath();
        qp.id = id;
        qp.kind = kind;
        qp.side = "local";
        qp.ownerDeviceId = ownerDeviceId;
        qp.labelKey = labelKey;
        qp.path = canonicalOrAbsolute(dir);
        boolean ok = dir.exists() && dir.isDirectory() && dir.canRead();
        qp.available = ok;
        if (!ok) {
            qp.unavailableReason = !dir.exists() ? "PATH_NOT_FOUND" : "PATH_NOT_ACCESSIBLE";
        }
        return qp;
    }

    private static String canonicalOrAbsolute(File dir) {
        try {
            return dir.getCanonicalPath();
        } catch (Exception e) {
            return dir.getAbsolutePath();
        }
    }

    private static File resolveDesktopDir() {
        if (isWindows()) {
            probeWindowsKnownFoldersOnce();
            if (cachedWindowsDesktop != null) {
                return new File(cachedWindowsDesktop);
            }
        }
        String userHome = System.getProperty("user.home");
        if (userHome == null || userHome.trim().isEmpty()) {
            return null;
        }
        return new File(userHome, "Desktop");
    }

    private static File resolveDownloadsDir() {
        if (isWindows()) {
            probeWindowsKnownFoldersOnce();
            if (cachedWindowsDownloads != null) {
                return new File(cachedWindowsDownloads);
            }
        }
        String userHome = System.getProperty("user.home");
        if (userHome == null || userHome.trim().isEmpty()) {
            return null;
        }
        return new File(userHome, "Downloads");
    }

    private static synchronized void probeWindowsKnownFoldersOnce() {
        if (windowsRegistryProbed) {
            return;
        }
        windowsRegistryProbed = true;
        cachedWindowsDesktop = queryWindowsUserShellFolder("Desktop");
        cachedWindowsDownloads = queryWindowsUserShellFolder("{374DE290-123F-4565-9164-39C4925E467B}");
    }

    private static String queryWindowsUserShellFolder(String valueName) {
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(Arrays.asList(
                    "reg", "query",
                    "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\User Shell Folders",
                    "/v", valueName));
            pb.redirectErrorStream(true);
            proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            if (!proc.waitFor(800L, TimeUnit.MILLISECONDS) || proc.exitValue() != 0) {
                return null;
            }
            String[] lines = sb.toString().split("\n");
            for (String line : lines) {
                if (line.contains(valueName)) {
                    int regIdx = line.indexOf("REG_EXPAND_SZ");
                    int len = "REG_EXPAND_SZ".length();
                    if (regIdx < 0) {
                        regIdx = line.indexOf("REG_SZ");
                        len = "REG_SZ".length();
                    }
                    if (regIdx >= 0) {
                        String raw = line.substring(regIdx + len).trim();
                        if (!raw.isEmpty()) {
                            return expandWindowsEnv(raw);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
        return null;
    }

    static String expandWindowsEnv(String raw) {
        String userProfile = System.getenv("USERPROFILE");
        if (userProfile == null || userProfile.trim().isEmpty()) {
            userProfile = System.getProperty("user.home", "");
        }
        String result = raw.replace("%USERPROFILE%", userProfile);
        String oneDrive = System.getenv("OneDrive");
        if (oneDrive != null && !oneDrive.trim().isEmpty()) {
            result = result.replace("%OneDrive%", oneDrive);
        }
        return result;
    }

    private static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase().contains("win");
    }
}
