package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.Constraint;
import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.KeyDecl;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

public record ConfigKeyBounds(String key, String leaf, BigDecimal min, BigDecimal max, String unit) {
    public static List<ConfigKeyBounds> of(String domain, String topLevelKey) {
        List<ConfigKeyBounds> bounds = new ArrayList<>();
        for (KeyDecl row : ConfigKeyRegistry.current().rows(domain)) {
            if (!row.topLevelKey().equals(topLevelKey) || row.constraint() == null) {
                continue;
            }
            Constraint constraint = row.constraint();
            bounds.add(new ConfigKeyBounds(row.key(), row.key().substring(domain.length() + 1),
                    constraint.min(), constraint.max(), constraint.unit()));
        }
        return List.copyOf(bounds);
    }
}
