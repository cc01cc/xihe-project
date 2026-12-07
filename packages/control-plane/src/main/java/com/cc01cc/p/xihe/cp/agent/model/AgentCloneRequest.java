package com.cc01cc.p.xihe.cp.agent.model;

import java.util.List;
import java.util.UUID;

/**
 * task-1914: {@code mode=runtime} copies the live principal, {@code mode=template} only derives a
 * new template from it. Both modes take a name and optional role bindings; neither copies memory,
 * calendar, notebook, token, run, session, audit or credential rows.
 */
public record AgentCloneRequest(String name, String mode, List<UUID> presetIds) {

    public static final String MODE_RUNTIME = "runtime";
    public static final String MODE_TEMPLATE = "template";
}
