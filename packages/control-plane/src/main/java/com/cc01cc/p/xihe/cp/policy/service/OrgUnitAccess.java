package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.util.Optional;
import java.util.UUID;

@Component
public class OrgUnitAccess {
    private final OrgUnitReadRepository units;
    private final RequesterAuthority authority;
    public OrgUnitAccess(OrgUnitReadRepository units, RequesterAuthority authority) {
        this.units = units;
        this.authority = authority;
    }
    public Scope resolve(String atom) {
        UUID caller = authority.currentSubjectId();
        if (caller == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "authentication required");
        }
        Optional<OrgUnitReadRepository.MembershipRow> membership = units.findHumanMembership(caller);
        if (membership.isEmpty() && !authority.holdsActionAtom(atom)) {
            throw notFound();
        }
        if (membership.isEmpty()) {
            return new Scope(null, null);
        }
        if (!authority.holdsActionAtom(atom)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    atom + " is required for this org-unit operation");
        }
        return new Scope(membership.get().orgUnitId(), membership.get().path());
    }
    public UUID currentSubjectId() {
        return authority.currentSubjectId();
    }
    public String currentActorId() {
        UUID caller = authority.currentSubjectId();
        return caller == null ? null : caller.toString();
    }
    public static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "ORG_UNIT_NOT_FOUND", "org unit not found");
    }
    public static boolean within(String path, String scopePath) {
        return path.equals(scopePath) || path.startsWith(scopePath + ".");
    }
    public static UUID parseUuid(String value, String code) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, code + ": " + value);
        }
    }
    public record Scope(UUID unitId, String path) {
        public void requireWithin(String targetPath) {
            if (path != null && !OrgUnitAccess.within(targetPath, path)) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "org unit is outside the caller's governance scope");
            }
        }
        public boolean wholeTree() {
            return path == null;
        }
    }
}
