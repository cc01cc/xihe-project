import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import OrgUnitMemberCreateDialog from "../components/OrgUnitMemberCreateDialog.vue";

/**
 * task-1400 M5（用户 2026-11-28 裁定）：创建成员 = **一个对话框、同一个表单**。
 * 钉三件事：类型是表单里的字段（切换只换字段、没有下一步）；人类走 `POST /users`
 * 且一次性临时密码页内展示一次；智能体走 principal 创建契约。两者都同批加入当前单元。
 */

const UNIT = { id: "u-root", name: "研发部", parentId: null, depth: 0, hasChildren: false };

interface Call {
    method: string;
    path: string;
    body: string;
}

let calls: Call[] = [];

type Handler = (url: URL, method: string) => { status: number; body?: unknown };

function mockApi(handler: Handler): void {
    calls = [];
    vi.spyOn(globalThis, "fetch").mockImplementation((input, init) => {
        const raw =
            typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
        const url = new URL(raw, "http://localhost");
        const method = (init?.method ?? "GET").toUpperCase();
        calls.push({
            method,
            path: url.pathname + url.search,
            body: typeof init?.body === "string" ? init.body : "",
        });
        const reply = handler(url, method);
        return Promise.resolve(
            new Response(reply.body === undefined ? null : JSON.stringify(reply.body), {
                status: reply.status,
                headers: reply.body === undefined ? {} : { "content-type": "application/json" },
            }),
        );
    });
}

function defaultHandler(url: URL, method: string): { status: number; body?: unknown } {
    if (url.pathname === "/api/v1/users" && method === "POST") {
        return {
            status: 201,
            body: {
                user: { id: "u-new", email: "new@example.com" },
                temporaryPassword: "Tmp#1400",
            },
        };
    }
    if (url.pathname === "/api/v1/agent-principals" && method === "POST") {
        return { status: 201, body: { principalId: "p-new" } };
    }
    if (url.pathname.startsWith("/api/v1/org-units/u-root/members/") && method === "PUT") {
        return { status: 200, body: { memberId: url.pathname.split("/").pop() } };
    }
    return { status: 200, body: {} };
}

function field(testid: string): HTMLElement | null {
    return document.body.querySelector(`[data-testid="${testid}"]`);
}

async function fill(testid: string, value: string): Promise<void> {
    const input = field(testid) as HTMLInputElement;
    input.value = value;
    input.dispatchEvent(new Event("input", { bubbles: true }));
    await flushPromises();
}

async function mountDialog() {
    const refresh = vi.fn<() => Promise<void>>(async () => undefined);
    const wrapper = mount(OrgUnitMemberCreateDialog, {
        props: { unit: UNIT, open: true, refresh },
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
    await flushPromises();
    return { wrapper, refresh };
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    vi.restoreAllMocks();
    document.body.innerHTML = "";
});

describe("task-1400 M5：单表单创建成员", () => {
    it("类型是同一个表单里的字段：切换只换字段，没有「下一步」", async () => {
        mockApi(defaultHandler);
        const { wrapper } = await mountDialog();

        expect(field("org-member-create-email")).not.toBeNull();
        expect(field("org-member-create-agent-name")).toBeNull();
        expect(document.body.textContent).not.toContain("下一步");

        (field("org-member-create-kind-agent") as HTMLButtonElement).click();
        await flushPromises();
        expect(field("org-member-create-email")).toBeNull();
        expect(field("org-member-create-agent-name")).not.toBeNull();
        // 一个提交按钮，全程同一个 testid。
        expect(
            document.body.querySelectorAll('[data-testid="org-member-create-submit"]').length,
        ).toBe(1);
        wrapper.unmount();
    });

    it("人类：非法邮箱禁用提交；合法后 POST /users → 一次性密码 → 同批加入本单元", async () => {
        mockApi(defaultHandler);
        const { wrapper, refresh } = await mountDialog();

        await fill("org-member-create-email", "not-an-email");
        const submit = field("org-member-create-submit") as HTMLButtonElement;
        expect(submit.disabled).toBe(true);

        await fill("org-member-create-email", "new@example.com");
        expect((field("org-member-create-submit") as HTMLButtonElement).disabled).toBe(false);
        (field("org-member-create-submit") as HTMLButtonElement).click();
        await flushPromises();

        const created = calls.find(
            (call) => call.method === "POST" && call.path === "/api/v1/users",
        );
        expect(created, "没有调用 POST /api/v1/users").toBeTruthy();
        expect(JSON.parse(created!.body)).toMatchObject({ email: "new@example.com" });
        const placed = calls.find(
            (call) =>
                call.method === "PUT" &&
                call.path.endsWith("/org-units/u-root/members/u-new?memberKind=human"),
        );
        expect(placed, "创建后没有放进当前单元").toBeTruthy();
        expect(refresh).toHaveBeenCalledTimes(1);

        // 一次性密码只在这里出现，且带复制入口。
        expect(field("org-member-create-password-value")?.textContent?.trim()).toBe("Tmp#1400");
        expect(field("org-member-create-copy")).not.toBeNull();
        wrapper.unmount();
    });

    it("智能体：只走 principal 创建契约（不发 POST /users），memberKind=agent_principal 入单元", async () => {
        mockApi(defaultHandler);
        const { wrapper } = await mountDialog();

        (field("org-member-create-kind-agent") as HTMLButtonElement).click();
        await flushPromises();
        await fill("org-member-create-agent-name", "Codebot");
        (field("org-member-create-submit") as HTMLButtonElement).click();
        await flushPromises();

        expect(calls.some((call) => call.method === "POST" && call.path === "/api/v1/users")).toBe(
            false,
        );
        const created = calls.find(
            (call) => call.method === "POST" && call.path === "/api/v1/agent-principals",
        );
        expect(created, "没有调用 POST /api/v1/agent-principals").toBeTruthy();
        expect(JSON.parse(created!.body)).toMatchObject({ name: "Codebot" });
        expect(
            calls.some(
                (call) =>
                    call.method === "PUT" &&
                    call.path.endsWith(
                        "/org-units/u-root/members/p-new?memberKind=agent_principal",
                    ),
            ),
        ).toBe(true);
        // 智能体没有一次性密码页。
        expect(field("org-member-create-password")).toBeNull();
        wrapper.unmount();
    });
});
