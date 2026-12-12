package com.cc01cc.p.xihe.cp.skill;

public record SkillAttachmentView(String path, long sizeBytes, String sha256, String kind) {
    public static final String KIND_REFERENCE = "reference";
    public static final String KIND_SCRIPT = "script";
    public static final String KIND_ASSET = "asset";
}
