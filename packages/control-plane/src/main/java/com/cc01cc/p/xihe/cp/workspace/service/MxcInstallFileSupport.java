package com.cc01cc.p.xihe.cp.workspace.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Manifest, JSON and directory cleanup helpers. */
final class MxcInstallFileSupport {
    private static final Logger logger = LoggerFactory.getLogger(MxcManagedInstallService.class);
    private final MxcManagedInstallService owner;

    MxcInstallFileSupport(MxcManagedInstallService owner) {
        this.owner = owner;
    }
    static String toJson(Map<String, Object> body) {
        try {
            return tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(body);
        } catch (tools.jackson.core.JacksonException error) {
            throw new IllegalStateException(error);
        }
    }
    static String detailFor(String reason) {
        return switch (reason) {
            case MxcManagedInstallService.MXC_NOT_INSTALLED -> "MXC is not installed. Use the one-click managed installer: it writes only "
                    + "under the Xihe-owned directory (" + MxcManagedInstallService.resolveInstallDir(null) + ").";
            case MxcManagedInstallService.MXC_CHECKSUM_MISMATCH -> "The managed MXC executable does not match its pinned sha256. "
                    + "Reinstall from the pinned release; PATH fallback is intentionally refused.";
            default -> reason;
        };
    }
    static void deleteQuietly(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(entry -> {
                try {
                    Files.deleteIfExists(entry);
                } catch (IOException error) {
                    MxcManagedInstallService.log.warn("Cleaning MXC staging {} failed: {}", entry, error.getMessage());
                }
            });
        } catch (IOException error) {
            MxcManagedInstallService.log.warn("Cleaning MXC staging root {} failed: {}", path, error.getMessage());
        }
    }
    static void cleanupEmpty(Path dir) {
        try {
            if (Files.isDirectory(dir) && MxcManagedInstallService.isEmpty(dir)) {
                Files.deleteIfExists(dir);
            }
        } catch (IOException ignored) {
        }
    }
}
