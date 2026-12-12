package com.cc01cc.p.xihe.cp.policy;

import java.util.List;
import java.util.UUID;

public final class PresetGovernanceViews {
    private PresetGovernanceViews() {
    }
    public record AtomView(String actionClass, String resource) {
    }
    public record MissingAtomView(String actionClass, String resource,
                                  List<UUID> originPresetIds) {
    }
    public record ExtraAtomView(String actionClass, String resource, UUID originPresetId) {
    }
    public record ScopeDiffView(String scopeType, UUID scopeId,
                                List<MissingAtomView> missing,
                                List<ExtraAtomView> extra,
                                List<AtomView> localAdded,
                                List<AtomView> overridden,
                                boolean inSync) {
    }
    public record SummaryView(int missing, int extra, int localAdded, int overridden,
                              boolean changed) {
    }
    public record CompareView(String subjectType, UUID subjectId,
                              List<ScopeDiffView> scopes, SummaryView summary) {
    }
    public record RealignView(int created, int deleted, boolean changed, int scopes, String source) {
    }
}
