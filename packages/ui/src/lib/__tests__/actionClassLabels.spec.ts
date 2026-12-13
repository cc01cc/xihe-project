/**
 * 判据行为守卫：动作类别展示名。
 *
 * <p>`check-atom-display` 只认模板里有没有本地化入口（`actionLabel(`/`atomDisplayLabel(` 等），
 * 它管不到「换出来的词对不对」。所以词表本身要有单测，否则把 `read` 映射成「写入」也没人发现。</p>
 */
import { describe, expect, it } from "vitest";
import { actionClassLabel } from "../actionClassLabels";

/** 假翻译器：键命中就给中文，未命中回键名（与 vue-i18n 的缺键回退同形）。 */
function translate(key: string): string {
    const dict: Record<string, string> = {
        "common.actionClassRead": "读取",
        "common.actionClassWrite": "写入",
        "common.actionClassDelete": "删除",
        "common.actionClassManage": "管理",
        "common.actionClassExecute": "执行",
        "settings.permissionAtom.credentialManage": "凭据管理",
    };
    return dict[key] ?? key;
}

describe("actionClassLabel", () => {
    it("动作动词走词表", () => {
        expect(actionClassLabel("read", translate)).toBe("读取");
        expect(actionClassLabel("WRITE", translate)).toBe("写入");
        expect(actionClassLabel("delete", translate)).toBe("删除");
    });

    it("登记过的能力原子走原子词表", () => {
        expect(actionClassLabel("credential_manage", translate)).toBe("凭据管理");
    });

    it("未登记的值回退原码（不编名字）", () => {
        expect(actionClassLabel("MANAGE_ROLES", translate)).toBe("MANAGE_ROLES");
        expect(actionClassLabel("cap:workspace:admin", translate)).toBe("cap:workspace:admin");
    });

    it("空值给空串，由调用方决定占位", () => {
        expect(actionClassLabel(null, translate)).toBe("");
        expect(actionClassLabel("   ", translate)).toBe("");
    });
});
