package com.cc01cc.p.xihe.cp.auth;

import java.util.List;

public record CapabilitiesView(boolean isInstanceAdmin, boolean isInstanceSuper,
                               List<String> workspaceAdminOf) {
    public static final CapabilitiesView NONE = new CapabilitiesView(false, false, List.of());
    public CapabilitiesView {
        workspaceAdminOf = workspaceAdminOf == null ? List.of() : List.copyOf(workspaceAdminOf);
    }
}
