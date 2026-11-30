package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.platform.PlatformPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Downloads the ONNX Runtime native libraries on the first launch instead of bundling
 * them inside the mod jar.
 *
 * <p>The mod jar only embeds the ~220 KB ONNX Runtime Java API. The platform specific
 * native libraries (libonnxruntime / onnxruntime4j_jni and, for the CUDA and DirectML
 * builds, the execution-provider libraries) are fetched once, unpacked into
 * {@code mods/terrain-diffusion-next/runtime/native-<variant>-<platform>/}, and exposed
 * to ONNX Runtime through the {@code onnxruntime.native.path} system property.
 *
 * <p>There is a single universal jar: the runtime backend is chosen at first launch from
 * the OS, the CPU architecture and whether an NVIDIA driver is present (CUDA when available,
 * DirectML on Windows, CPU everywhere else; {@code runtime.backend} overrides this). The CPU
 * and CUDA runtimes come from Maven Central, the DirectML runtime (a custom build shipped in
 * this repository) comes from the repository's raw file URL.
 *
 * <p>This method must run before any {@code ai.onnxruntime} class is initialized,
 * otherwise ONNX Runtime would try to load its natives from the (now empty) jar resources.
 */
public final class RuntimeNativeManager {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeNativeManager.class);

    private static final String MODS_DIR_NAME = "mods";
    private static final String MOD_DIR_NAME = "terrain-diffusion-next";
    private static final String RUNTIME_DIR_NAME = "runtime";
    private static final String READY_MARKER = "ready.txt";

    private static final int CONNECT_TIMEOUT_SECONDS = 10;
    private static final int REQUEST_TIMEOUT_SECONDS = 60;

    private static final String MAVEN_CENTRAL = "https://repo1.maven.org/maven2";
    private static final String MAVEN_APACHE = "https://repo.maven.apache.org/maven2";
    private static final String DEFAULT_DML_URL =
            "https://raw.githubusercontent.com/Klisuaiji/Terrain-Diffusion-Next/main/libs/onnxruntime-dml.jar";

    private static volatile boolean ready;
    private static volatile String backend = "unknown";
    private static volatile boolean nvidiaCheckDone;
    private static volatile boolean nvidiaAvailable;

    private RuntimeNativeManager() {}

    /** Runtime archive metadata for one build variant. */
    private record RuntimeArchive(String fileName, String sha256, long sizeBytes, List<String> urls) {}

    /** Backend actually installed ("cpu", "cuda" or "windows"), for diagnostics. */
    public static String installedBackend() {
        return backend;
    }

    /**
     * Ensures the native libraries for the current variant/platform are present and
     * configures {@code onnxruntime.native.path}. Safe to call multiple times.
     */
    public static synchronized void ensureNativesReady() {
        if (ready) {
            return;
        }
        Thread currentThread = Thread.currentThread();
        ClassLoader previousLoader = currentThread.getContextClassLoader();
        // onnxruntime loads its natives from the thread context class loader resources;
        // pin it to the mod class loader while we touch the runtime.
        currentThread.setContextClassLoader(RuntimeNativeManager.class.getClassLoader());
        try {
            doEnsureNativesReady();
            ready = true;
        } finally {
            currentThread.setContextClassLoader(previousLoader);
        }
    }

    private static void doEnsureNativesReady() {
        String platform = currentPlatform();
        Throwable lastFailure = null;
        List<String> attempted = new ArrayList<>();

        for (String variant : candidateVariants(platform)) {
            RuntimeArchive archive = archiveFor(variant, platform);
            if (archive == null) {
                continue;
            }
            Path nativeDir = runtimeDir().resolve("native-" + variant + "-" + platform);
            try {
                if (isReady(nativeDir, archive, platform)) {
                    LOG.info("ONNX Runtime natives already installed in {}", nativeDir);
                } else {
                    installNatives(variant, archive, platform, nativeDir);
                }
                System.setProperty("onnxruntime.native.path", nativeDir.toAbsolutePath().toString());
                backend = variant;
                LOG.info("ONNX Runtime backend ready: {} ({})", variant, platform);
                return;
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "Interrupted while installing the ONNX Runtime native libraries", e);
                }
                lastFailure = e;
                attempted.add(variant);
                LOG.warn("Could not install the {} ONNX Runtime on {}: {}. Trying the next backend...",
                        variant, platform, e.getMessage());
            }
        }

        throw new IllegalStateException("Could not install any ONNX Runtime native libraries on platform "
                + platform + (attempted.isEmpty() ? "." : " (tried " + attempted + ").")
                + " Check your network connection and set runtime.backend=cpu in "
                + "mods/terrain-diffusion-next/terrain-diffusion-next.properties if the problem persists.",
                lastFailure);
    }

    private static void installNatives(String variant, RuntimeArchive archive, String platform, Path nativeDir)
            throws IOException, InterruptedException {
        Files.createDirectories(nativeDir);
        Path archivePath = runtimeDir().resolve("downloads").resolve(archive.fileName());
        if (!Files.exists(archivePath) || Files.size(archivePath) != archive.sizeBytes()) {
            download(archive, archivePath);
        } else {
            LOG.info("Using cached runtime archive {}", archivePath.getFileName());
        }
        verifySha256(archivePath, archive.sha256());
        int extracted = extractNatives(archivePath, platform, nativeDir);
        if (extracted == 0) {
            throw new IOException("Runtime archive " + archive.fileName()
                    + " contains no native libraries for platform " + platform);
        }
        Files.writeString(nativeDir.resolve(READY_MARKER), archive.sha256());
        Files.deleteIfExists(archivePath);
        LOG.info("Installed {} ONNX Runtime native libraries for {} ({}) in {}",
                extracted, variant, platform, nativeDir);
    }

    /** Ordered runtime backends to try for this machine. */
    private static List<String> candidateVariants(String platform) {
        String requested = TerrainDiffusionConfig.runtimeBackend();
        switch (requested) {
            case "cpu":
                return List.of("cpu");
            case "cuda":
                return List.of("cuda", "cpu");
            case "dml":
            case "directml":
                return List.of("windows", "cpu");
            default:
                break;
        }
        if (platform.startsWith("win")) {
            return nvidiaPresent() ? List.of("cuda", "windows", "cpu") : List.of("windows", "cpu");
        }
        if (platform.startsWith("linux")) {
            return nvidiaPresent() ? List.of("cuda", "cpu") : List.of("cpu");
        }
        // macOS ships CoreML inside the CPU package.
        return List.of("cpu");
    }

    /** Best-effort check for an NVIDIA driver (the CUDA runtime needs it, and it is not distributable). */
    private static boolean nvidiaPresent() {
        if (nvidiaCheckDone) {
            return nvidiaAvailable;
        }
        boolean present = false;
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                present = Files.exists(Path.of("C:\\Windows\\System32\\nvidia-smi.exe"))
                        || Files.exists(Path.of("C:\\Program Files\\NVIDIA Corporation\\NVSMI\\nvidia-smi.exe"))
                        || System.getenv("CUDA_PATH") != null;
            } else if (os.contains("linux")) {
                present = Files.exists(Path.of("/proc/driver/nvidia/version"))
                        || Files.exists(Path.of("/dev/nvidia0"))
                        || Files.isRegularFile(Path.of("/usr/lib/x86_64-linux-gnu/libcuda.so.1"))
                        || Files.isRegularFile(Path.of("/usr/lib64/libcuda.so.1"));
            }
        } catch (RuntimeException e) {
            LOG.debug("NVIDIA probe failed: {}", e.getMessage());
        }
        nvidiaAvailable = present;
        nvidiaCheckDone = true;
        if (!present) {
            LOG.info("No NVIDIA driver detected; the universal build will use a non-CUDA runtime.");
        }
        return present;
    }

    private static boolean isReady(Path nativeDir, RuntimeArchive archive, String platform) {
        Path marker = nativeDir.resolve(READY_MARKER);
        if (!Files.exists(marker)) {
            return false;
        }
        try {
            if (!archive.sha256().equalsIgnoreCase(Files.readString(marker).trim())) {
                return false;
            }
        } catch (IOException e) {
            return false;
        }
        for (String required : requiredLibraries(platform)) {
            if (!Files.exists(nativeDir.resolve(required))) {
                return false;
            }
        }
        return true;
    }

    private static List<String> requiredLibraries(String platform) {
        List<String> required = new ArrayList<>();
        if (platform.startsWith("linux")) {
            required.add("libonnxruntime.so");
            required.add("libonnxruntime4j_jni.so");
        } else if (platform.startsWith("win")) {
            required.add("onnxruntime.dll");
            required.add("onnxruntime4j_jni.dll");
        } else {
            required.add("libonnxruntime.dylib");
            required.add("libonnxruntime4j_jni.dylib");
        }
        return required;
    }

    private static RuntimeArchive archiveFor(String variant, String platform) {
        switch (variant) {
            case "cuda":
                if (!platform.startsWith("linux") && !platform.startsWith("win")) {
                    return null;
                }
                return new RuntimeArchive(
                        "onnxruntime_gpu-1.20.0.jar",
                        "ab70f78259cc730ef27072ca83fd4cea5682e51530081cf12be2ecd2910fa4e4",
                        551497783L,
                        mavenUrls("com/microsoft/onnxruntime/onnxruntime_gpu/1.20.0/onnxruntime_gpu-1.20.0.jar"));
            case "windows":
                if (!platform.startsWith("win")) {
                    return null;
                }
                List<String> dmlUrls = new ArrayList<>();
                String override = TerrainDiffusionConfig.runtimeDmlUrl();
                if (override != null && !override.isBlank()) {
                    dmlUrls.add(override.trim());
                }
                dmlUrls.add(DEFAULT_DML_URL);
                return new RuntimeArchive(
                        "onnxruntime-dml-1.0.jar",
                        "fd5156eed8993ca0b9255012abd47402e833970d047258b1115957e1e7c26d7f",
                        6782563L,
                        dmlUrls);
            case "cpu":
            default:
                return new RuntimeArchive(
                        "onnxruntime-1.20.0.jar",
                        "c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8",
                        92987839L,
                        mavenUrls("com/microsoft/onnxruntime/onnxruntime/1.20.0/onnxruntime-1.20.0.jar"));
        }
    }

    private static List<String> mavenUrls(String path) {
        List<String> urls = new ArrayList<>();
        String mirrors = TerrainDiffusionConfig.runtimeMavenMirrors();
        if (mirrors != null) {
            for (String mirror : mirrors.split(",")) {
                String host = mirror.trim();
                if (!host.isEmpty()) {
                    urls.add(trimTrailingSlash(host) + "/" + path);
                }
            }
        }
        urls.add(MAVEN_CENTRAL + "/" + path);
        urls.add(MAVEN_APACHE + "/" + path);
        return urls;
    }

    private static String trimTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static void download(RuntimeArchive archive, Path target) throws IOException, InterruptedException {
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        IOException lastFailure = null;
        for (String url : archive.urls()) {
            try {
                LOG.info("Downloading ONNX Runtime natives ({} MB) from {}",
                        archive.sizeBytes() / (1024 * 1024), url);
                HttpClient client = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                        .build();
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                        .GET()
                        .build();
                try (InputStream in = connect(client, request, target)) {
                    Files.copy(in, temporary, StandardCopyOption.REPLACE_EXISTING);
                }
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException e) {
                Files.deleteIfExists(temporary);
                lastFailure = e;
                LOG.warn("Download from {} failed: {}. Trying next source...", url, e.getMessage());
            }
        }
        throw new IOException("All download sources failed for " + archive.fileName(), lastFailure);
    }

    private static InputStream connect(HttpClient client, HttpRequest request, Path target)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("HTTP " + response.statusCode() + " while downloading " + target.getFileName());
        }
        return response.body();
    }

    private static void verifySha256(Path file, String expected) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            String actual = toHex(digest.digest());
            if (!actual.equalsIgnoreCase(expected)) {
                Files.deleteIfExists(file);
                throw new IOException("Checksum mismatch for " + file.getFileName() + ": expected " + expected + ", got " + actual);
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    /** Extracts only the current platform's native libraries, flattened into {@code targetDir}. */
    private static int extractNatives(Path archive, String platform, Path targetDir) throws IOException {
        int count = 0;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            String prefix = "ai/onnxruntime/native/" + platform + "/";
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith(prefix) || entry.isDirectory()) {
                    continue;
                }
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                if (!isNativeLibrary(fileName)) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    Files.copy(in, targetDir.resolve(fileName), StandardCopyOption.REPLACE_EXISTING);
                }
                count++;
            }
        }
        return count;
    }

    private static boolean isNativeLibrary(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".so") || lower.endsWith(".dll") || lower.endsWith(".dylib");
    }

    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(String.format("%02x", value));
        }
        return builder.toString();
    }

    private static String currentPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean aarch64 = arch.equals("aarch64") || arch.equals("arm64");
        if (os.contains("win")) {
            return "win-x64";
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return aarch64 ? "osx-aarch64" : "osx-x64";
        }
        return aarch64 ? "linux-aarch64" : "linux-x64";
    }

    private static Path runtimeDir() {
        return PlatformPaths.gameDir()
                .resolve(MODS_DIR_NAME)
                .resolve(MOD_DIR_NAME)
                .resolve(RUNTIME_DIR_NAME);
    }
}
