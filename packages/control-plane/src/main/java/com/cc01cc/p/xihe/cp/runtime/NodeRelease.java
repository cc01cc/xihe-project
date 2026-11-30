package com.cc01cc.p.xihe.cp.runtime;

import java.net.URI;
import java.nio.file.Path;
import java.util.Locale;

/** One pinned Node release selected for the current host architecture. */
record NodeRelease(
        String version,
        String platform,
        String archiveName,
        URI sourceUri,
        String sourceKind,
        String sourceDisplay,
        String archiveSha256,
        long archiveBytes) {

    static NodeRelease resolve(
            String versionRaw,
            String mirrorBaseRaw,
            String archivePathRaw,
            String winX64Sha256,
            String winArm64Sha256,
            long winX64Bytes,
            long winArm64Bytes) {
        String version = versionRaw == null ? "" : versionRaw.trim().replaceFirst("^v", "");
        if (!version.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) {
            throw new IllegalStateException("cp.mcp.node.version must be a plain Node version");
        }
        String platform = currentPlatform();
        String archiveName = "node-v" + version + "-" + platform + ".zip";
        String expectedSha = switch (platform) {
            case "win-x64" -> winX64Sha256;
            case "win-arm64" -> winArm64Sha256;
            default -> throw new IllegalStateException("unsupported Node runtime platform: "
                    + platform);
        };
        long bytes = switch (platform) {
            case "win-x64" -> winX64Bytes;
            case "win-arm64" -> winArm64Bytes;
            default -> 0L;
        };
        if (expectedSha == null || !expectedSha.matches("[0-9a-fA-F]{64}") || bytes <= 0) {
            throw new IllegalStateException("Node runtime pin is invalid for " + platform);
        }
        if (archivePathRaw != null && !archivePathRaw.isBlank()) {
            Path local = Path.of(archivePathRaw.trim()).toAbsolutePath().normalize();
            return new NodeRelease(version, platform, archiveName, local.toUri(), "local",
                    local.toString(), expectedSha.toLowerCase(Locale.ROOT), bytes);
        }
        if (mirrorBaseRaw != null && !mirrorBaseRaw.isBlank()) {
            String base = mirrorBaseRaw.trim().replaceAll("/+$", "");
            URI source = URI.create(base + "/v" + version + "/" + archiveName);
            return new NodeRelease(version, platform, archiveName, source, "mirror",
                    source.toString(), expectedSha.toLowerCase(Locale.ROOT), bytes);
        }
        URI source = URI.create("https://nodejs.org/dist/v" + version + "/" + archiveName);
        return new NodeRelease(version, platform, archiveName, source, "official",
                source.toString(), expectedSha.toLowerCase(Locale.ROOT), bytes);
    }

    static String currentPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("windows")) {
            throw new IllegalStateException("portable Node runtime install is Windows-only");
        }
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if ("amd64".equals(arch) || "x86_64".equals(arch)) {
            return "win-x64";
        }
        if ("aarch64".equals(arch) || "arm64".equals(arch)) {
            return "win-arm64";
        }
        throw new IllegalStateException("unsupported Windows architecture: " + arch);
    }

    String executableName() {
        return platform.startsWith("win-") ? "node.exe" : "node";
    }
}
