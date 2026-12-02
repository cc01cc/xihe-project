package com.cc01cc.p.xihe.cp.run;

import java.util.List;
import java.util.Map;

public interface RunWorkspaceRootsReader {
    List<Map<String, String>> declaredRootsForRun(String workspaceId);
}
