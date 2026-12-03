package com.cc01cc.p.xihe.cp.files;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.beans.factory.annotation.Value;

import java.nio.file.Path;

/** Deployment wiring for the local blob backend. */
@Configuration(proxyBeanMethods = false)
public class FileStorageConfiguration {

    /** One LocalBlobStore belongs to one XH instance; this quota never spans instances. */
    private static final long DEFAULT_INSTANCE_QUOTA_BYTES = 50L * 1024 * 1024 * 1024;
    private static final String DEFAULT_BASE_PATH = "/data/xihe/blobs";

    @Bean
    @Lazy
    public LocalBlobStore localBlobStore(
            @Value("${XIHE_FILES_BASE_PATH:/data/xihe/blobs}") String basePath) {
        String configured = basePath == null || basePath.isBlank()
                ? DEFAULT_BASE_PATH : basePath;
        return new LocalBlobStore(Path.of(configured), DEFAULT_INSTANCE_QUOTA_BYTES);
    }
}
