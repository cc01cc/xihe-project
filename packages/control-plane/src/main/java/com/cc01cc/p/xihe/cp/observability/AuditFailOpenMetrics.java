package com.cc01cc.p.xihe.cp.observability;

import com.cc01cc.p.xihe.cp.util.AuditFailOpenMetricSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class AuditFailOpenMetrics {
    public static final String METRIC_PREFIX = "xihe.audit.fail_open.";
    public static final List<String> COMPONENTS = List.of(
            "workspace_created",
            "session_snapshot",
            "checkpoint_revert",
            "checkpoint_revert_unwired");
    private final MeterRegistry registry;
    private final Map<String, LongSupplier> suppliers;
    @Autowired
    public AuditFailOpenMetrics(MeterRegistry registry,
            List<AuditFailOpenMetricSource> sources) {
        this(registry, collect(sources));
    }
    AuditFailOpenMetrics(MeterRegistry registry, Map<String, LongSupplier> suppliers) {
        this.registry = registry;
        this.suppliers = new LinkedHashMap<>(suppliers);
        register();
    }
    private static Map<String, LongSupplier> collect(List<AuditFailOpenMetricSource> sources) {
        Map<String, LongSupplier> wired = new LinkedHashMap<>();
        if (sources == null) {
            return wired;
        }
        for (AuditFailOpenMetricSource source : sources) {
            if (source == null) {
                continue;
            }
            String component = source.auditFailOpenComponent();
            if (component != null && COMPONENTS.contains(component)) {
                wired.putIfAbsent(component, source::auditFailOpenFailureCount);
            }
        }
        return wired;
    }
    private void register() {
        suppliers.forEach((component, value) -> Gauge
                .builder(METRIC_PREFIX + "failures", value, LongSupplier::getAsLong)
                .tag("component", component)
                .description("fail-open audit write failures (0 = no failure, see wiring.incomplete)")
                .register(registry));
        Gauge.builder(METRIC_PREFIX + "wiring.registered", suppliers, Map::size)
                .description("fail-open counters actually registered")
                .register(registry);
        Gauge.builder(METRIC_PREFIX + "wiring.expected", COMPONENTS, List::size)
                .description("fail-open counters this build expects to expose")
                .register(registry);
        Gauge.builder(METRIC_PREFIX + "wiring.incomplete",
                        suppliers, wired -> (double) (COMPONENTS.size() - wired.size()))
                .description("0 = wiring complete; >0 = counters not wired (0 failures is then unreadable)")
                .register(registry);
    }
    public List<String> wiredComponents() {
        return List.copyOf(suppliers.keySet());
    }
}
