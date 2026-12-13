/**
 * PLAN-0683 附件预览预算夹具的 UI 步骤与观测原语。
 *
 * <p>由 `attachment-preview-budget.spec.ts` 拆分而来。
 */
import { statSync, writeFileSync } from "node:fs";
import { expect, type APIRequestContext, type Page } from "@playwright/test";
import { ChatPage } from "../../page-objects/pages";
import { workspaceSessionPath } from "../../../src/lib/routes";
import { agentName } from "./agent-name";
import { createSessionWithPrincipal, provisionWorkspaceAgentPrincipal } from "./agent-principal";
import { ensureFakeUserProvider } from "./fake-provider";
import {
    awaitOperationCompletedForRun,
    registerJourneyUser,
    seedPage,
    sendChat,
    waitForControlPlaneAgentReady,
} from "./journey";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import {
    FIXTURE_BYTES,
    CSV_NAME,
    PNG_NAME,
    FILLER_MESSAGE_COUNT,
    FIXTURE_MESSAGE_AGE_MINUTES,
    PNG_1X1_BASE64,
    PG,
    UI_URL,
    requireFixture,
    setFixtureState,
    setJourneyCtxState,
    evidence,
    repoCaliber,
    sqlLiteral,
    psql,
    psqlScalar,
    psqlNumber,
    buildOriginalCsv,
    buildFixtureBytes,
    buildFillerValues,
    resolveStoragePath,
} from "./attachment-preview-fixtures";

export async function waitForMessageCountStable(page: Page): Promise<number> {
    const bubbles = page.locator('[data-slot="message"]');
    let previous = -1;
    await expect
        .poll(
            async () => {
                const count = await bubbles.count();
                const stable = count > 0 && count === previous;
                previous = count;
                return stable;
            },
            { timeout: LONG_TIMEOUT_MS, intervals: [200, 300, 500] },
        )
        .toBe(true);
    return bubbles.count();
}

export interface ScrollSnapshot {
    scrollTop: number;
    clientHeight: number;
    scrollHeight: number;
}

export async function scrollSnapshot(page: Page): Promise<ScrollSnapshot> {
    return page.getByTestId("message-scroller-viewport").evaluate((element: HTMLElement) => ({
        scrollTop: element.scrollTop,
        clientHeight: element.clientHeight,
        scrollHeight: element.scrollHeight,
    }));
}

// ---------------------------------------------------------------------------
// 夹具准备（真 UI 上传 → 同事务换字节 → 三方核对）
// ---------------------------------------------------------------------------

export async function prepareFixture(request: APIRequestContext, page: Page): Promise<void> {
    // ① 真链路身份：建号 → workspace → CP/Agent 就绪 → fake 用户 provider → principal → session。
    const journey = await registerJourneyUser(request, "plan0683-preview");
    setJourneyCtxState(journey);
    const workspaceId = journey.workspaceId;
    const headers = { ...journey.headers, "X-Workspace-Id": workspaceId };
    await waitForControlPlaneAgentReady(request, headers);
    const auth = { accessToken: journey.authToken, workspaceId };
    await ensureFakeUserProvider(request, auth);
    const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
        name: agentName("Plan0683Preview", Date.now()),
        actions: ["read"],
        systemPrompt: "Reply briefly.",
    });
    const sessionId = await createSessionWithPrincipal(request, auth, {
        principalId,
        title: "PLAN-0683 attachment preview budget",
        workspaceId,
    });

    // ② 真 UI 上传两个附件并发送，让 CP 自己写 messages.attachments。
    const chat = new ChatPage(page);
    seedPage(page, journey);
    await page.goto(`${UI_URL}${workspaceSessionPath(workspaceId, sessionId)}`);
    // 新会话 messages 为空时 ChatPanel 不挂 MessageList（`v-if="messages.length > 0"`），
    // 空态只有欢迎语 + composer ⇒ 就绪探针只能用 composer；首条消息落库后 message-list 才出现。
    await expect(chat.input).toBeVisible({ timeout: LONG_TIMEOUT_MS });

    const csvBuffer = buildOriginalCsv();
    const pngBuffer = Buffer.from(PNG_1X1_BASE64, "base64");
    const uploadPromise = page.waitForResponse(
        (response) =>
            response.request().method() === "POST" &&
            new URL(response.url()).pathname === `/api/v1/sessions/${sessionId}/attachments`,
        { timeout: LONG_TIMEOUT_MS },
    );
    const chatPromise = page.waitForResponse(
        (response) =>
            response.request().method() === "POST" &&
            new URL(response.url()).pathname === "/api/v1/chat",
        { timeout: LONG_TIMEOUT_MS },
    );
    await chat.attachFiles([
        { name: CSV_NAME, mimeType: "text/csv", buffer: csvBuffer },
        { name: PNG_NAME, mimeType: "image/png", buffer: pngBuffer },
    ]);
    await expect(page.getByTestId("selected-attachment")).toHaveCount(2, {
        timeout: LONG_TIMEOUT_MS,
    });
    await sendChat(page, "PLAN-0683 fixture-only：附件预览预算夹具");

    const uploadResponse = await uploadPromise;
    const uploadStatusText = uploadResponse.status();
    const uploadBody = await uploadResponse.text();
    if (uploadStatusText !== 200) {
        throw new Error(`[PLAN-0683] 附件上传失败 ${uploadStatusText}: ${uploadBody}`);
    }
    const uploadResult = JSON.parse(uploadBody) as {
        success?: Array<{ id: string; name: string; type: string; size: number; url: string }>;
        failed?: Array<{ fileName: string; reason: string }>;
    };
    const failed = uploadResult.failed ?? [];
    expect(failed, `附件上传 failed 非空: ${JSON.stringify(failed)}`).toEqual([]);
    const uploaded = uploadResult.success ?? [];
    const csvUploaded = uploaded.find((file) => file.name === CSV_NAME);
    const pngUploaded = uploaded.find((file) => file.name === PNG_NAME);
    if (!csvUploaded || !pngUploaded) {
        throw new Error(`[PLAN-0683] 上传响应缺少夹具文件: ${JSON.stringify(uploaded)}`);
    }
    expect(csvUploaded.size, "真上传 CSV 字节数应等于夹具 buffer 长度").toBe(csvBuffer.byteLength);
    expect(pngUploaded.size, "真上传 PNG 字节数应等于夹具 buffer 长度").toBe(pngBuffer.byteLength);

    const chatResponse = await chatPromise;
    const chatStatus = chatResponse.status();
    const chatBody = await chatResponse.text();
    if (chatStatus !== 202) {
        throw new Error(`[PLAN-0683] POST /api/v1/chat 期望 202，实际 ${chatStatus}: ${chatBody}`);
    }
    const runId = (JSON.parse(chatBody) as { runId?: string }).runId;
    if (!runId) throw new Error("[PLAN-0683] POST /api/v1/chat 响应缺少 runId");
    await awaitOperationCompletedForRun(request, headers, runId);

    // ③ 读出真实写入的行（消息 / 分支 / 附件 JSON / 存储路径）。
    const messageId = psqlScalar(
        `select id from messages where session_id = ${sqlLiteral(sessionId)} ` +
            "and role = 'USER' order by created_at desc limit 1",
    );
    if (!messageId) throw new Error("[PLAN-0683] 找不到夹具用户消息");
    const branchId = psqlScalar(
        `select branch_id from messages where id = ${sqlLiteral(messageId)}`,
    );
    if (!branchId) throw new Error("[PLAN-0683] 夹具消息缺少 branch_id");
    const attachmentsJsonBefore = psqlScalar(
        `select attachments from messages where id = ${sqlLiteral(messageId)}`,
    );
    if (!attachmentsJsonBefore) throw new Error("[PLAN-0683] 夹具消息 attachments 为空");
    const csvStoragePath = psqlScalar(
        `select storage_path from files where id = ${sqlLiteral(csvUploaded.id)}`,
    );
    if (!csvStoragePath) throw new Error("[PLAN-0683] 找不到 CSV 附件的 storage_path");

    type MessageAttachmentRef = { fileId: string; name: string; type: string; size: number };
    const refsBefore = JSON.parse(attachmentsJsonBefore) as MessageAttachmentRef[];
    expect(refsBefore.length, "messages.attachments 应含两个附件").toBe(2);
    expect(refsBefore.map((item) => item.name).sort()).toEqual([CSV_NAME, PNG_NAME].sort());
    const csvRefBefore = refsBefore.find((item) => item.name === CSV_NAME);
    expect(csvRefBefore?.size, "messages.attachments 里 CSV size 应等于真上传大小").toBe(
        csvBuffer.byteLength,
    );

    // ④ 先写磁盘字节（Lead 指定顺序：writeFileSync 在前，再进同一事务改两个表）。
    const resolvedStoragePath = resolveStoragePath(csvStoragePath);
    const statBefore = statSync(resolvedStoragePath);
    expect(
        statBefore.size,
        `[PLAN-0683] 上传后磁盘字节与 DB 不一致（path=${resolvedStoragePath}）；` +
            "存储路径解析失效时绝不继续跑 UI 断言",
    ).toBe(csvBuffer.byteLength);
    const fixtureBytes = buildFixtureBytes();
    writeFileSync(resolvedStoragePath, fixtureBytes);

    // 就地把 CSV 引用改成夹具字节数：`refsAfter` 只喂给下面的事务 SQL，`refsBefore` 此后再无读取；
    // 在 `map` 回调里展开对象会被 `oxc/no-map-spread` 判为多余分配。
    const refsAfter = refsBefore.map((item) =>
        item.name === CSV_NAME ? Object.assign(item, { size: FIXTURE_BYTES }) : item,
    );
    const transactionSql = [
        "BEGIN;",
        `update files set size_bytes = ${FIXTURE_BYTES} where id = ${sqlLiteral(csvUploaded.id)};`,
        `update messages set attachments = ${sqlLiteral(JSON.stringify(refsAfter))}, ` +
            `created_at = now() - interval '${FIXTURE_MESSAGE_AGE_MINUTES} minutes' ` +
            `where id = ${sqlLiteral(messageId)};`,
        `insert into messages (id, session_id, branch_id, role, content, created_at) values ${buildFillerValues(
            sessionId,
            branchId,
        )};`,
        "COMMIT;",
    ].join("\n");
    psql(transactionSql);

    // ⑤ 三方核对：磁盘 / files.size_bytes / messages.attachments.size 必须同时等于 12582912。
    const statBytesOnDisk = statSync(resolvedStoragePath).size;
    const sizeBytesInFilesTable = psqlNumber(
        `select size_bytes from files where id = ${sqlLiteral(csvUploaded.id)}`,
    );
    const refsVerified = JSON.parse(
        psqlScalar(`select attachments from messages where id = ${sqlLiteral(messageId)}`),
    ) as MessageAttachmentRef[];
    const sizeInMessagesJson = refsVerified.find((item) => item.name === CSV_NAME)?.size ?? -1;
    const fillerMessageCount = psqlNumber(
        `select count(*) from messages where session_id = ${sqlLiteral(sessionId)} ` +
            `and content like 'filler %'`,
    );
    const messageCountAfterFixture = psqlNumber(
        `select count(*) from messages where session_id = ${sqlLiteral(sessionId)}`,
    );
    expect(
        { statBytesOnDisk, sizeBytesInFilesTable, sizeInMessagesJson },
        "fixture 三处字节数必须一致（磁盘 / files.size_bytes / messages.attachments.size）",
    ).toEqual({
        statBytesOnDisk: FIXTURE_BYTES,
        sizeBytesInFilesTable: FIXTURE_BYTES,
        sizeInMessagesJson: FIXTURE_BYTES,
    });
    expect(fillerMessageCount, "填充消息条数应与夹具设定一致").toBe(FILLER_MESSAGE_COUNT);
    expect(messageCountAfterFixture, "夹具后消息总数至少为填充 + 1").toBeGreaterThan(
        FILLER_MESSAGE_COUNT,
    );

    setFixtureState({
        workspaceId,
        sessionId,
        messageId,
        branchId,
        csvFileId: csvUploaded.id,
        pngFileId: pngUploaded.id,
        originalUploadBytes: csvBuffer.byteLength,
        csvStoragePathFromDb: csvStoragePath,
        transactionSql,
        fillerMessageCount,
        messageCountAfterFixture,
        sizeBytesInFilesTable,
        sizeInMessagesJson,
        statBytesOnDisk,
    });
    evidence.fixture = requireFixture();
    evidence.caliber = repoCaliber();
    evidence.pg = { ...PG };
    console.log(
        `[PLAN-0683] fixture ready session=${sessionId} message=${messageId} ` +
            `csv=${uploaded.find((file) => file.name === CSV_NAME)?.id} ` +
            `bytes=${statBytesOnDisk} fillers=${fillerMessageCount} messages=${messageCountAfterFixture}`,
    );
}

// ---------------------------------------------------------------------------
// 用例
// ---------------------------------------------------------------------------
