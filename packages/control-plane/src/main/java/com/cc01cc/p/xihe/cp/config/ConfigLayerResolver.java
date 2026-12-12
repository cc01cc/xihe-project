package com.cc01cc.p.xihe.cp.config;

import java.util.List;
import java.util.function.Function;

public final class ConfigLayerResolver {
    public static final String LAYER_WORKSPACE = "workspace";
    public static final String LAYER_WORKSPACE_DEFAULT = "workspace-default";
    public static final String LAYER_USER = "user";
    public static final String LAYER_INSTANCE = "instance";
    public static final List<String> DB_LAYERS_HIGH_TO_LOW = List.of(
            LAYER_WORKSPACE, LAYER_WORKSPACE_DEFAULT, LAYER_USER, LAYER_INSTANCE);
    public static final List<String> DB_LAYERS_LOW_TO_HIGH = List.of(
            LAYER_INSTANCE, LAYER_USER, LAYER_WORKSPACE_DEFAULT, LAYER_WORKSPACE);
    private ConfigLayerResolver() {}
    public record LayerHit<T>(String layer, T value) {}
    public static <T> LayerHit<T> firstConfigured(Function<String, T> reader) {
        for (String layer : DB_LAYERS_HIGH_TO_LOW) {
            T value = reader.apply(layer);
            if (value != null) {
                return new LayerHit<>(layer, value);
            }
        }
        return new LayerHit<>(null, null);
    }
}
