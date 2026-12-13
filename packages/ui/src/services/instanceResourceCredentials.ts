/**
 * 实例凭据（instance credentials）的读 / 建 / 改 / 删 / 揭示。
 *
 * 从 `instanceResources.ts` 整段外移，引用共享底座。
 */
import { request } from "../composables/api";
import {
    BASE,
    asRecord,
    nullableStr,
    num,
    str,
    wireStateOf,
    withId,
} from "./instanceResourceShared";
import type {
    InstanceCredential,
    InstanceCredentialCreateRequest,
    InstanceCredentialListResponse,
    InstanceCredentialRevealResponse,
} from "./instanceResourceShared";

function normalizeCredential(value: unknown): InstanceCredential {
    const raw = asRecord(value);
    return {
        id: str(raw.id),
        label: str(raw.label) || str(raw.name),
        kind: raw.kind === "key_pair" ? "key_pair" : "token",
        deliveryTier: raw.deliveryTier === "reveal" ? "reveal" : "lease",
        status: raw.status === "disabled" ? "disabled" : "active",
        fingerprint: str(raw.fingerprint),
        revision: num(raw.revision, 1),
        createdAt: nullableStr(raw.createdAt),
        replacedAt: nullableStr(raw.replacedAt),
        referenceCount: num(raw.referenceCount),
        states: {
            label: wireStateOf(raw, ["label", "name"]),
            kind: wireStateOf(raw, ["kind"]),
            deliveryTier: wireStateOf(raw, ["deliveryTier"]),
            status: wireStateOf(raw, ["status"]),
            fingerprint: wireStateOf(raw, ["fingerprint"]),
            revision: wireStateOf(raw, ["revision"]),
            references: wireStateOf(raw, ["referenceCount"]),
            createdAt: wireStateOf(raw, ["createdAt"]),
            replacedAt: wireStateOf(raw, ["replacedAt"]),
        },
    };
}

export function listInstanceCredentials(): Promise<InstanceCredentialListResponse> {
    return request<unknown>(BASE.credentials).then((payload) => {
        const raw = asRecord(payload);
        const rows = Array.isArray(raw.credentials)
            ? raw.credentials
            : Array.isArray(payload)
              ? payload
              : [];
        return {
            credentials: rows.map(normalizeCredential),
            count: num(raw.count, rows.length),
        };
    });
}

export function createInstanceCredential(
    input: InstanceCredentialCreateRequest,
): Promise<InstanceCredential> {
    return request<unknown>(BASE.credentials, {
        method: "POST",
        body: JSON.stringify(input),
    }).then(normalizeCredential);
}

export function updateInstanceCredential(
    id: string,
    input: Partial<Pick<InstanceCredential, "label" | "status">>,
): Promise<InstanceCredential> {
    return request<unknown>(withId(BASE.credentials, id), {
        method: "PATCH",
        body: JSON.stringify(input),
    }).then(normalizeCredential);
}

export function deleteInstanceCredential(id: string): Promise<void> {
    return request<void>(withId(BASE.credentials, id), { method: "DELETE" });
}

/**
 * 一次性取明文（`{id}/reveal`）。注意：既有的用户作用域 reveal 要求 step-up 密码
 * （`/credentials/{id}/reveal` + `{password}`）；实例作用域是否沿用同一道 step-up 由 CP 定，
 * 这里**按同一形态发**，缺密码时 CP 的 4xx 会走错误面 —— 不在这里猜。
 */
export function revealInstanceCredential(
    id: string,
    password: string,
): Promise<InstanceCredentialRevealResponse> {
    return request<unknown>(withId(BASE.credentials, `${id}/reveal`), {
        method: "POST",
        body: JSON.stringify({ password }),
    }).then((payload) => {
        const raw = asRecord(payload);
        return {
            id: nullableStr(raw.id) ?? id,
            label: nullableStr(raw.label) ?? undefined,
            kind: raw.kind === "key_pair" ? "key_pair" : raw.kind === "token" ? "token" : undefined,
            token: nullableStr(raw.token) ?? undefined,
            accessKey: nullableStr(raw.accessKey) ?? undefined,
            secretKey: nullableStr(raw.secretKey) ?? undefined,
        };
    });
}
