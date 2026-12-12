package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.Arrays;
import java.util.List;

public enum PluginBindingState {
    PENDING("pending"),
    ENABLED("enabled"),
    DEGRADED("degraded"),
    SUSPENDED("suspended"),
    DISABLED("disabled");
    private final String wire;
    PluginBindingState(String wire) {
        this.wire = wire;
    }
    public String wire() {
        return wire;
    }
    public static List<String> wireValues() {
        return Arrays.stream(values()).map(PluginBindingState::wire).toList();
    }
    public static PluginBindingState of(String value) {
        for (PluginBindingState state : values()) {
            if (state.wire.equals(value)) {
                return state;
            }
        }
        throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INVALID_BINDING_STATE",
                "plugin_bindings.state holds an unknown value: " + value);
    }
    public boolean operatorWritable() {
        return this == ENABLED || this == DISABLED;
    }
    public static PluginBindingState parseOperatorState(String value) {
        if (value == null || value.isBlank()) {
            throw invalid("state is required when provided");
        }
        PluginBindingState state;
        try {
            state = of(value.trim().toLowerCase(java.util.Locale.ROOT));
        } catch (CpApiException e) {
            throw invalid("unknown binding state " + value + "; expected one of "
                    + String.join("|", wireValues()));
        }
        if (!state.operatorWritable()) {
            throw invalid("state " + state.wire()
                    + " is written by the control plane, not by the operator; use enabled|disabled");
        }
        return state;
    }
    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
