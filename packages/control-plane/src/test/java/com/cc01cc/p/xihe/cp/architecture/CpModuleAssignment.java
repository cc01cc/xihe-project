package com.cc01cc.p.xihe.cp.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.library.dependencies.SliceAssignment;
import com.tngtech.archunit.library.dependencies.SliceIdentifier;

import java.util.Set;

/**
 * Pure package-level capability ownership assignment (task-1873).
 *
 * <p>Every production class under {@code com.cc01cc.p.xihe.cp.<slice>} belongs to {@code <slice>},
 * with only {@code egress}/{@code proxy} consolidated into {@code credentials} and {@code trigger}
 * consolidated into {@code workspace}. Legacy mixed packages ({@code controller}, {@code service},
 * {@code entity}, {@code repository}) are retired and rejected if reintroduced.</p>
 */
final class CpModuleAssignment implements SliceAssignment {

    private static final String ROOT = "com.cc01cc.p.xihe.cp";
    private static final Set<String> RETIRED_MIXED = Set.of("controller", "service", "entity", "repository");

    String ownerOf(JavaClass type) {
        if (type.isArray()) {
            type = type.getBaseComponentType();
        }
        String packageName = type.getPackageName();
        if (packageName.equals(ROOT)) {
            return "bootstrap";
        }
        if (!packageName.startsWith(ROOT + ".")) {
            return null;
        }
        String localPackage = packageName.substring(ROOT.length() + 1);
        String top = localPackage.split("\\.", 2)[0];
        if (RETIRED_MIXED.contains(top)) {
            throw new IllegalArgumentException("Unassigned mixed-package production type: " + type.getName());
        }
        if ("egress".equals(top) || "proxy".equals(top)) {
            return "credentials";
        }
        if ("trigger".equals(top)) {
            return "workspace";
        }
        return top;
    }

    @Override
    public SliceIdentifier getIdentifierOf(JavaClass type) {
        String owner = ownerOf(type);
        return owner == null ? SliceIdentifier.ignore() : SliceIdentifier.of(owner);
    }

    @Override
    public String getDescription() {
        return "the package-level CP capability ownership matrix";
    }
}
