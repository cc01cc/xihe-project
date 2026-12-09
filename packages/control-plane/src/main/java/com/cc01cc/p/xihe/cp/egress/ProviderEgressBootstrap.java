package com.cc01cc.p.xihe.cp.egress;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Deployment-lane seed for provider egress that must be set before a connection is created.
 *
 * <p>The product path stays instance config. This runner only lets an isolated E2E stack opt into
 * loopback / private fixture endpoints without inventing an egress env variable: when the
 * explicitly non-production switch is present, it writes the same instance keys as an administrator
 * would. The switch is off by default and is not part of the general egress contract.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ProviderEgressBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ProviderEgressBootstrap.class);

    private final ConfigService configService;
    private final boolean loopback;
    private final boolean privateNetwork;
    private final String extraOrigins;

    public ProviderEgressBootstrap(
            ConfigService configService,
            @Value("${cp.egress.fixture-seed.enabled:false}") boolean enabled,
            @Value("${cp.egress.fixture-seed.loopback:false}") boolean loopback,
            @Value("${cp.egress.fixture-seed.private:false}") boolean privateNetwork,
            @Value("${cp.egress.fixture-seed.extra-origins:}") String extraOrigins) {
        this.configService = configService;
        this.loopback = enabled && loopback;
        this.privateNetwork = enabled && privateNetwork;
        this.extraOrigins = enabled ? extraOrigins : "";
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!loopback && !privateNetwork && (extraOrigins == null || extraOrigins.isBlank())) {
            return;
        }
        Map<String, String> entries = new LinkedHashMap<>();
        String current = configService.layerEntries(
                "instance", ProviderEgressConfigReader.DOMAIN, null, null)
                .get(ProviderEgressConfigReader.KEY_ALLOWED_HOSTS);
        if (extraOrigins != null && !extraOrigins.isBlank()) {
            entries.put(ProviderEgressConfigReader.KEY_ALLOWED_HOSTS,
                    mergeOrigins(current, extraOrigins));
        }
        if (loopback) {
            entries.put(ProviderEgressConfigReader.KEY_ALLOW_LOOPBACK, "true");
        }
        if (privateNetwork) {
            entries.put(ProviderEgressConfigReader.KEY_ALLOW_PRIVATE, "true");
        }
        if (entries.isEmpty()) {
            return;
        }
        String invalid = ProviderEgressConfigReader.validateAllowedHosts(entries.get("allowedHosts"));
        if (invalid != null) {
            log.warn("[EGRESS] fixture seed rejected: {}", invalid);
            return;
        }
        configService.putLayer("instance", ProviderEgressConfigReader.DOMAIN, entries,
                "egress-fixture-seed", null, null);
        log.info("[EGRESS] fixture seed wrote provider-egress keys={}", entries.keySet());
    }

    private static String mergeOrigins(String current, String extra) {
        StringBuilder merged = new StringBuilder(current == null ? "" : current.trim());
        for (String origin : extra.split(",")) {
            String entry = origin.trim();
            if (entry.isEmpty() || merged.indexOf(entry) >= 0) {
                continue;
            }
            if (merged.length() > 0) {
                merged.append(',');
            }
            merged.append(entry);
        }
        return merged.toString();
    }
}
