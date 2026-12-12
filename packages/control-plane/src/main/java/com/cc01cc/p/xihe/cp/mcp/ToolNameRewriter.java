package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.stereotype.Component;

@Component
public class ToolNameRewriter {
    public String addPrefix(String backend, String toolName) {
        return backend + "__" + toolName;
    }
    public String[] removePrefix(String prefixedName) {
        int sep = prefixedName.indexOf("__");
        if (sep == -1) {
            return new String[]{"", prefixedName};
        }
        return new String[]{
            prefixedName.substring(0, sep),
            prefixedName.substring(sep + 2)
        };
    }
}
