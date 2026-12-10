package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/** Synthetic identity for Runtime infrastructure callbacks. */
public final class RuntimeInfraAuthentication extends UsernamePasswordAuthenticationToken {

    private static final long serialVersionUID = 1L;

    private RuntimeInfraAuthentication() {
        super("runtime-infra", null,
                List.of(new SimpleGrantedAuthority(CapabilityAuthorities.CAP_RUNTIME_INFRA)));
    }

    public static RuntimeInfraAuthentication of() {
        return new RuntimeInfraAuthentication();
    }
}
