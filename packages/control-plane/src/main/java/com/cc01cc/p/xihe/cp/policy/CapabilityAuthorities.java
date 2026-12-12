package com.cc01cc.p.xihe.cp.policy;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

public final class CapabilityAuthorities {
    public static final String CAP_INSTANCE_ADMIN =
            PermissionAtomCatalog.authorityOf(PermissionAtomCatalog.CAP_INSTANCE_ADMIN);
    public static final String CAP_INSTANCE_SUPER =
            PermissionAtomCatalog.authorityOf(PermissionAtomCatalog.CAP_INSTANCE_SUPER);
    public static final String CAP_INTERNAL_SERVICE = PermissionAtomCatalog.AUTHORITY_PREFIX
            + "internal_service";
    public static final String CAP_RUNTIME_INFRA = PermissionAtomCatalog.AUTHORITY_PREFIX
            + "runtime_infra";
    public static final String CAP_AGENT_SERVICE = PermissionAtomCatalog.AUTHORITY_PREFIX
            + "agent_service";
    public static final String CAP_CREDENTIAL_OPERATOR = PermissionAtomCatalog.AUTHORITY_PREFIX
            + "credential_operator";
    private CapabilityAuthorities() {
    }
    public static Set<String> capabilities(Authentication authentication) {
        if (authentication == null) {
            return Set.of();
        }
        Set<String> capabilities = new LinkedHashSet<>();
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String name = authority.getAuthority();
            if (name != null && name.startsWith(PermissionAtomCatalog.AUTHORITY_PREFIX)) {
                capabilities.add(name);
            }
        }
        return Set.copyOf(capabilities);
    }
    public static boolean hasCapability(Authentication authentication, String capability) {
        if (authentication == null || capability == null) {
            return false;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            if (capability.equals(authority.getAuthority())) {
                return true;
            }
        }
        return false;
    }
    public static boolean hasCapability(String capability) {
        return hasCapability(currentAuthentication(), capability);
    }
    public static boolean isInstanceAdmin(Authentication authentication) {
        return hasCapability(authentication, CAP_INSTANCE_ADMIN);
    }
    public static boolean isInstanceAdmin() {
        return isInstanceAdmin(currentAuthentication());
    }
    public static boolean isInstanceSuper(Authentication authentication) {
        return hasCapability(authentication, CAP_INSTANCE_SUPER);
    }
    public static boolean isInternalService(Authentication authentication) {
        return hasCapability(authentication, CAP_INTERNAL_SERVICE);
    }
    private static Authentication currentAuthentication() {
        return Optional.ofNullable(SecurityContextHolder.getContext().getAuthentication())
                .orElse(null);
    }
}
