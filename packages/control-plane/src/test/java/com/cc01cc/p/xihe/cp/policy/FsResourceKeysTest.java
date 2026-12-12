package com.cc01cc.p.xihe.cp.policy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FsResourceKeysTest {
    @Test
    void pathUnderRootBecomesDeclarationKey() {
        assertEquals("fs:ws-1/src/app.ts",
                FsResourceKeys.declarationKey("ws-1", "H:/ws", "H:\\ws\\src\\app.ts"));
    }
    @Test
    void rootItselfIsTheBareKey() {
        assertEquals("fs:ws-1", FsResourceKeys.declarationKey("ws-1", "H:/ws/", "h:/WS"));
    }
    @Test
    void outsideRootOrDotSegmentsOrNonPathAreRefused() {
        assertNull(FsResourceKeys.declarationKey("ws-1", "H:/ws", "H:/other/x"), "根外不得生成键");
        assertNull(FsResourceKeys.declarationKey("ws-1", "H:/ws", "H:/ws/../etc"), "点段 fail-closed");
        assertNull(FsResourceKeys.declarationKey("ws-1", "H:/ws", "credential:abc"), "非路径不得生成键");
        assertNull(FsResourceKeys.declarationKey("", "H:/ws", "H:/ws/a"), "空命名空间不得生成键");
        assertNull(FsResourceKeys.declarationKey(null, "H:/ws", "H:/ws/a"));
    }
    @Test
    void prefixSiblingIsNotWithin() {
        assertNull(FsResourceKeys.declarationKey("ws-1", "H:/ws", "H:/wsx/a"));
    }
    @Test
    void workspaceIdMustBeAUuid() {
        FsResourceKeys keys = new FsResourceKeys(null, null);
        assertNull(keys.parseWorkspaceId("ws-1"), "非 UUID 命名空间 fail-closed");
        assertNull(keys.parseWorkspaceId(" "));
        assertNotNull(keys.parseWorkspaceId("3f2a1b4c-0000-4000-8000-000000000001"));
    }
    @Test
    void unnormalizedGrantKeyStillIntersectsThroughPhysicalKey() {
        String workspaceId = "3f2a1b4c-0000-4000-8000-000000000001";
        String root = "H:/ws";
        String grantResource = "fs:" + workspaceId + "/SRC";
        String requestResource = FsResourceKeys.declarationKey(workspaceId, root, "H:\\WS\\src\\App.ts");
        assertNotNull(requestResource);
        Map<String, ResourceIdentity.RootScope> scopes = Map.of(workspaceId,
                new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.WORKSPACE, root));
        Boolean matched = ResourceIdentity.matchesDeclaration(grantResource, requestResource, scopes::get);
        assertEquals(Boolean.TRUE, matched, "phys 相等即必须相交");
        assertFalse(grantResource.equalsIgnoreCase(requestResource) && grantResource.equals(requestResource));
        assertTrue(grantResource.endsWith("/SRC"), "授予行保持未归一形态");
        assertTrue(requestResource.endsWith("/src/app.ts"), "生产者输出已词法归一");
    }
    @Test
    void relativePathsBecomeDeclarationKeysInTheSameNamespace() {
        String workspaceId = "3f2a1b4c-0000-4000-8000-000000000001";
        assertEquals("fs:" + workspaceId + "/src/app.ts",
                FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "src/app.ts"));
        assertEquals("fs:" + workspaceId + "/src/app.ts",
                FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "  src\\app.ts  "),
                "反斜杠与首尾空白按词法归一");
        assertEquals("fs:" + workspaceId + "/src",
                FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "src/"),
                "尾斜杠剥除后不留空段");
        assertEquals("src/app", FsResourceKeys.plainRelative(" src/app/ "), "首尾空白与尾斜杠归一");
    }
    @Test
    void relativeShapesThatCouldWidenOrEscapeAreRefused() {
        String workspaceId = "3f2a1b4c-0000-4000-8000-000000000001";
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", null));
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "   "), "空相对路径");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "/abs/path"),
                "绝对路径不是相对形态");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "C:/Windows"),
                "盘符形态");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws",
                "fs:" + workspaceId + "/src"), "已是声明键，不许二次包装");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws",
                "https://example.com/a"), "URL 不是路径");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "src/*"),
                "通配符不可换算成前缀语义");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "src/../secret/x"),
                "点段 fail-closed");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "./src/a.ts"),
                "点段 fail-closed（就地）");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "src//a.ts"),
                "空段 fail-closed");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws",
                "\\\\server\\share\\a.ts"), "UNC fail-closed");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, "H:/ws", "a".repeat(1025)),
                "超过长度上限");
        assertNull(FsResourceKeys.declarationKeyFromRelative(workspaceId, null, "src/a.ts"),
                "缺根");
    }
    @Test
    void relativeKeyLookupRefusesANonUuidNamespace() {
        FsResourceKeys keys = new FsResourceKeys(null, null);
        assertNull(keys.declarationKeyForRelative("not-a-uuid", "src/a.ts"));
        assertNull(keys.declarationKeyForRelative(null, "src/a.ts"));
    }
}
