package top.weixiansen574.hybridfilexfer.pc.engine;

import org.junit.Assert;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Release artifact gate for HFX-Revived v4.5-0 M-0a (TC-01 / G0A-2):
 * 1. :core classes inside hfx-engine shadow JAR are 100% Java 8 (major 52) with zero UI/PrintStream refs.
 * 2. Shadow JAR ships exactly one SLF4J 2.0.7 SLF4JServiceProvider (SimpleServiceProvider) and zero 1.7.x binder.
 * 3. SLF4J logging from the shadow JAR writes strictly to stderr and never pollutes stdout NDJSON.
 */
public class ShadowJarProviderGateTest {

    private static final String CORE_PREFIX = "top/weixiansen574/hybridfilexfer/core/";
    private static final String PROVIDER_RESOURCE = "META-INF/services/org.slf4j.spi.SLF4JServiceProvider";
    private static final String EXPECTED_PROVIDER = "org.slf4j.simple.SimpleServiceProvider";
    private static final String EXPECTED_SLF4J_VERSION = "2.0.7";

    private Path locateEngineShadowJar() throws IOException {
        Path libsDir = Paths.get("build", "libs").toAbsolutePath().normalize();
        Assert.assertTrue("Expected pc-engine build/libs directory to exist: " + libsDir, Files.isDirectory(libsDir));
        try (java.util.stream.Stream<Path> stream = Files.list(libsDir)) {
            List<Path> matches = new ArrayList<>();
            stream.filter(p -> {
                String name = p.getFileName().toString();
                return name.startsWith("hfx-engine-") && name.endsWith(".jar");
            }).forEach(matches::add);
            Assert.assertEquals("Expected exactly one hfx-engine shadow JAR in " + libsDir + ", found: " + matches,
                    1, matches.size());
            return matches.get(0);
        }
    }

    @Test
    public void testShadowJarCoreBytecodeAndSingleSlf4j207Provider() throws Exception {
        Path shadowJar = locateEngineShadowJar();
        int coreClassCount = 0;
        List<String> nonJava8Core = new ArrayList<>();
        List<String> forbiddenRefs = new ArrayList<>();
        boolean foundLegacyBinder = false;
        String apiVersion = null;
        String simpleVersion = null;
        List<String> providers = new ArrayList<>();

        try (JarFile jar = new JarFile(shadowJar.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                Assert.assertFalse("JmDNS must not be packaged: " + name, name.startsWith("javax/jmdns/"));

                if ("org/slf4j/impl/StaticLoggerBinder.class".equals(name)) {
                    foundLegacyBinder = true;
                } else if (PROVIDER_RESOURCE.equals(name)) {
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(jar.getInputStream(entry), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            String trimmed = line.trim();
                            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                                providers.add(trimmed);
                            }
                        }
                    }
                } else if ("META-INF/maven/org.slf4j/slf4j-api/pom.properties".equals(name)) {
                    apiVersion = readMavenVersion(jar, entry);
                } else if ("META-INF/maven/org.slf4j/slf4j-simple/pom.properties".equals(name)) {
                    simpleVersion = readMavenVersion(jar, entry);
                } else if (name.startsWith(CORE_PREFIX) && name.endsWith(".class")) {
                    coreClassCount++;
                    byte[] bytecode = readAllBytes(jar.getInputStream(entry));
                    int major = readClassMajorVersion(bytecode);
                    if (major != 52) {
                        nonJava8Core.add(name + "(major=" + major + ")");
                    }
                    String latin1 = new String(bytecode, StandardCharsets.ISO_8859_1);
                    if (latin1.contains("android/")
                            || latin1.contains("java/awt/")
                            || latin1.contains("javax/swing/")
                            || latin1.contains("java/io/PrintStream")) {
                        forbiddenRefs.add(name);
                    }
                }
            }
        }

        Assert.assertTrue("Expected :core classes inside hfx-engine shadow JAR", coreClassCount >= 80);
        Assert.assertTrue("All :core classes must be Java 8 (major 52), violations: " + nonJava8Core,
                nonJava8Core.isEmpty());
        Assert.assertTrue(":core classes must have zero UI/PrintStream references, violations: " + forbiddenRefs,
                forbiddenRefs.isEmpty());
        Assert.assertFalse("Legacy SLF4J 1.7.x StaticLoggerBinder must not exist in shadow JAR", foundLegacyBinder);
        Assert.assertEquals("Expected slf4j-api version " + EXPECTED_SLF4J_VERSION, EXPECTED_SLF4J_VERSION, apiVersion);
        Assert.assertEquals("Expected slf4j-simple version " + EXPECTED_SLF4J_VERSION,
                EXPECTED_SLF4J_VERSION, simpleVersion);
        Assert.assertEquals("Shadow JAR must contain exactly one SLF4JServiceProvider", 1, providers.size());
        Assert.assertEquals("Unexpected SLF4JServiceProvider", EXPECTED_PROVIDER, providers.get(0));
    }

    @Test
    public void testSlf4jLogsToStderrNeverPollutingStdout() throws Exception {
        Path shadowJar = locateEngineShadowJar();
        String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String probeClasspath = shadowJar.toString() + File.pathSeparator + System.getProperty("java.class.path");

        ProcessBuilder pb = new ProcessBuilder(
                javaBin,
                "-cp",
                probeClasspath,
                Slf4jStderrProbeMain.class.getName()
        );
        Process proc = pb.start();
        String stdout = readStream(proc.getInputStream());
        String stderr = readStream(proc.getErrorStream());
        boolean finished = proc.waitFor(15, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            Assert.fail("SLF4J stderr probe process timed out");
        }

        Assert.assertEquals("SLF4J probe exited non-zero, stderr=" + stderr, 0, proc.exitValue());
        Assert.assertEquals("stdout must remain strictly pure NDJSON/sentinel without SLF4J output",
                "{\"probe\":\"clean_stdout\"}", stdout.trim());
        Assert.assertFalse("stderr must not contain SLF4J noProviders/NOP warnings: " + stderr,
                stderr.contains("No SLF4J providers") || stderr.contains("NOP") || stderr.contains("StaticLoggerBinder"));
        Assert.assertTrue("stderr must carry SLF4J simple logger output: " + stderr,
                stderr.contains("HFX_SLF4J_GATE_MARKER"));
    }

    public static final class Slf4jStderrProbeMain {
        public static void main(String[] args) {
            org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(Slf4jStderrProbeMain.class);
            logger.info("HFX_SLF4J_GATE_MARKER");
            System.out.println("{\"probe\":\"clean_stdout\"}");
            System.out.flush();
        }
    }

    private static String readMavenVersion(JarFile jar, JarEntry entry) throws IOException {
        Properties props = new Properties();
        try (InputStream in = jar.getInputStream(entry)) {
            props.load(in);
        }
        return props.getProperty("version");
    }

    private static int readClassMajorVersion(byte[] bytecode) throws IOException {
        try (DataInputStream dis = new DataInputStream(new java.io.ByteArrayInputStream(bytecode))) {
            int magic = dis.readInt();
            Assert.assertEquals("Invalid class file magic", 0xCAFEBABE, magic);
            dis.readUnsignedShort(); // minor
            return dis.readUnsignedShort(); // major
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        try (InputStream closable = in) {
            return closable.readAllBytes();
        }
    }

    private static String readStream(InputStream in) throws IOException {
        return new String(readAllBytes(in), StandardCharsets.UTF_8);
    }
}
