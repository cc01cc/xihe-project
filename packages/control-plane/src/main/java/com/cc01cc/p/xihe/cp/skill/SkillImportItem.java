package com.cc01cc.p.xihe.cp.skill;

import java.util.List;

public record SkillImportItem(
        String name,
        String description,
        String body,
        String sourcePath,
        List<SkillAttachmentView> attachments,
        Boolean trusted) {
    public SkillImportItem {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }
}
