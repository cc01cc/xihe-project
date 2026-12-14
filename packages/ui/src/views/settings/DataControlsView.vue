<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useT } from "@/i18n/useT";
import { logger } from "../../lib/logger";
import ImportPreview, { type ImportData } from "../../components/settings/ImportPreview.vue";
import { apiRaw } from "../../composables/api";
import SettingsPermissionGate from "../../components/settings/SettingsPermissionGate.vue";
import { useAuthStore } from "../../stores/auth";

const t = useT(),
    authStore = useAuthStore(),
    exporting = ref(false),
    importing = ref(false),
    importFile = ref<File | null>(null),
    showImportPreview = ref(false),
    result = ref<string | null>(null);
/**
 * 导入结果里的 `warnings[]`（CP 按域合并时跳过/降级项，如
 * `provider-connections: 1 credential(s) skipped - rebuild them via …`）。
 * 旧配置页 `ConfigSettings.vue` 有渲染（`config-import-warnings`），M1 页面替换时丢失；
 * 这里沿用同一 testid，文案直接展示 CP 原文（后端生成的自然语言，翻译反而失真）。
 */
const importWarnings = ref<string[]>([]);

// informational retention view + explicit workspace shadow cleanup.
// Constants are server-reported (N=50 / TTL 30d); the UI never invents them.
/**
 * **按动作分判** —— 每个按钮用**它真正调用的端点**的判据，整页一个 OR/AND
 * 都算错层（要么窄化一半、要么放宽另一半）：
 *
 * <ul>
 *   <li><b>import</b> → `POST /api/v1/config/import`，CP 门 = 动作原子 `WRITE_INSTANCE_CONTENT`
 *       （`ConfigController.java:572`）；</li>
 *   <li><b>导出设置</b> → `GET /api/v1/config/export`，CP 门 = **能力位**
 *       `hasAuthority('cap:instance:admin')`（`ConfigController.java:607-610`，注释写明那是
 *       「读内容 ∧ 看密文」的复合门，没有单一动作原子可表达 ⇒ 不能改成原子）；</li>
 *   <li><b>保留期清理</b> → 工作区成员面。</li>
 * </ul>
 *
 * **「导出会话」不是导出动作。** 它没有独立端点：若两个按钮都打
 * `GET /api/v1/config/export`，点「导出会话」会**成功下载**一份配置 JSON，只是命名为
 * `xihe-chats.json`：可点击、无报错、内容是错的（比 403 更难发现）。CP 侧已核：实例层配置
 * 导出只有 `ConfigController.java:631`（`:637` 硬限 instance 层，产物 = config KV + provider
 * 连接），会话导出只有**单会话 Markdown** `chat/SessionExportController.java:78`
 * （`GET /api/v1/sessions/{sessionId}/export?branchId=`），**没有批量会话导出路由**；
 * `service/ExportService.java` 的 `exportChats(userId)` 写完从未接线（孤儿能力）。
 * 新造端点属契约面变更（须单开 DSD），因此这里把假按钮改成**停用 + 常显说明**：
 * 静态 `disabled`（与能力位无关）＋ 就地指路会话内 `/export` 命令。
 * 判据（`DataControlsView.spec.ts` / `e2e/mock/data-controls.spec.ts`）：点它**不产生**
 * `/config/export` 请求、**不触发下载**；「导出设置」仍恰好一次且文件名不变。
 *
 * 密文可见性不是 UI 门：不持 `VIEW_SECRET_CONTENT` 时服务端**脱敏**而不是 403
 * （`ConfigController.java:93-99`）⇒ UI 不为它加第三个门。
 */
const canImport = computed(() => authStore.hasInstanceAtom("WRITE_INSTANCE_CONTENT"));
/** 能力位来自 `/auth/me` 投影（登录时即落地），不在本页的异步链上。 */
const canExport = computed(() => authStore.hasInstanceAdminCapability);

/**
 * 三态而不是两态：原子投影是异步的。若一上来就按「没权限」渲染 403，已授权用户会先看到一屏
 * 「权限不足」再跳成正常页（假 403）。`permissionsChecked` 落定前只渲染标题，两边的谎都不说。
 */
const permissionsChecked = ref(false);
/**
 * 403 卡片只在**实例数据面的两个动作都不可用**时出现（否则会连坐另一半：比如把「只有能力位」的
 * 账号挡在导出之外）。403 卡片仍点名 import 那一半的原子，因为它是唯一"可被授予"的机器码。
 * 这层门只守 import / export；保留期清理属 workspace 成员面，已拆到门外。
 */
const dataDenied = computed(() => permissionsChecked.value && !canImport.value && !canExport.value);

onMounted(async () => {
    // 先拿原子投影（单飞、失败 fail-closed），再决定取不取实例数据：无权限时不发请求。
    await authStore.ensureSelfPermissions();
    permissionsChecked.value = true;
});

async function exportSettings() {
    exporting.value = true;
    try {
        const res = await apiRaw("/config/export"),
            blob = await res.blob();
        downloadBlob(blob, "xihe-settings.json");
    } catch (e) {
        logger.error(`Settings export failed: ${e instanceof Error ? e.message : String(e)}`);
        result.value = "Export failed";
    }
    exporting.value = false;
}

function handleFileSelected(e: Event) {
    const files = (e.target as HTMLInputElement).files;
    if (!files?.length) return;
    importFile.value = files[0];
    showImportPreview.value = true;
}

async function handleConfirmImport(data: ImportData) {
    importing.value = true;
    importWarnings.value = [];
    try {
        const text = await data.file.text(),
            res = await apiRaw("/config/import", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: text,
            }),
            resultData = (await res.json()) as {
                imported?: number;
                skipped?: number;
                warnings?: unknown;
            };
        result.value = `Imported: ${resultData.imported}, Skipped: ${resultData.skipped}`;
        // 只渲染非空字符串；形状异常时降级为「无 warnings」而不是把 [object Object] 摆上页。
        importWarnings.value = Array.isArray(resultData.warnings)
            ? resultData.warnings.filter(
                  (warning): warning is string =>
                      typeof warning === "string" && warning.trim().length > 0,
              )
            : [];
    } catch (e) {
        logger.error(`Chats import failed: ${e instanceof Error ? e.message : String(e)}`);
        result.value = "Import failed";
        importWarnings.value = [];
    }
    importing.value = false;
    showImportPreview.value = false;
}

function handleCancelImport() {
    showImportPreview.value = false;
}

function downloadBlob(blob: Blob, filename: string) {
    const url = URL.createObjectURL(blob),
        a = document.createElement("a");
    a.href = url;
    a.download = filename;
    a.click();
    URL.revokeObjectURL(url);
}
</script>

<template>
    <div class="space-y-4">
        <h3 data-testid="settings-data-heading" class="font-medium">
            {{ t("settings.dataControls") }}
        </h3>

        <template v-if="permissionsChecked">
            <!-- 实例数据面（import 门 = 写原子 / export 门 = 能力位）：无授权时只留 403 说明；
                 实例主体不挂载 ⇒ 不会发出无谓请求。这层门**不再连坐**下面的
                 工作区切片保留 / 清理（那半条判据是 workspace 成员面，见本段下方）。 -->
            <SettingsPermissionGate
                v-if="dataDenied"
                variant="atom-denied"
                atom="WRITE_INSTANCE_CONTENT"
            />
            <div v-if="!dataDenied" class="space-y-2">
                <button
                    data-testid="settings-data-export-settings"
                    class="w-full px-3 py-2 rounded text-xs border bg-background hover:bg-muted text-left transition-colors"
                    :disabled="exporting || !canExport"
                    @click="exportSettings"
                >
                    {{ t("settings.exportSettings") }}
                </button>
                <!-- CP 无批量会话导出能力（单会话走 /export 命令）⇒ 停用并常显原因，
                     详见本文件头部注释与证据档 2026-11-20-data-controls-export。 -->
                <button
                    data-testid="settings-data-export-chats"
                    class="w-full px-3 py-2 rounded text-xs border bg-background text-left opacity-60"
                    disabled
                    aria-describedby="settings-data-export-chats-unavailable"
                >
                    {{ t("settings.exportChats") }}
                </button>
                <p
                    id="settings-data-export-chats-unavailable"
                    data-testid="settings-data-export-chats-unavailable"
                    class="text-xs leading-relaxed text-muted-foreground"
                >
                    {{ t("settings.exportChatsUnavailable", { command: "/export" }) }}
                </p>
                <!-- #3=A：导出那一半的判据是能力位（CP 的复合门），缺它时禁用 + 就地说明。 -->
                <p
                    v-if="!canExport"
                    data-testid="settings-data-export-denied"
                    class="text-xs leading-relaxed text-muted-foreground"
                >
                    {{
                        t("settings.ia.instanceExportCapabilityNeeded", {
                            capability: "cap:instance:admin",
                        })
                    }}
                </p>
            </div>

            <div v-if="!dataDenied" class="border-t pt-3 space-y-2">
                <button
                    data-testid="settings-data-import"
                    class="px-3 py-2 rounded text-xs border bg-background hover:bg-muted transition-colors disabled:pointer-events-none disabled:opacity-50"
                    :disabled="!canImport"
                    @click="($refs.fileInput as HTMLInputElement)?.click()"
                >
                    {{ t("settings.import") }}
                </button>
                <!-- #3=A：导入那一半的判据是动作原子（CP `ConfigController:572`），缺它时禁用 + 点名原子。 -->
                <p
                    v-if="!canImport"
                    data-testid="settings-data-import-denied"
                    class="text-xs leading-relaxed text-muted-foreground"
                >
                    {{
                        t("settings.ia.instanceWriteAtomNeeded", { atom: "WRITE_INSTANCE_CONTENT" })
                    }}
                </p>
                <input
                    ref="fileInput"
                    data-testid="settings-data-import-file"
                    type="file"
                    accept=".json"
                    :aria-label="t('settings.import')"
                    class="hidden"
                    @change="handleFileSelected"
                />

                <ImportPreview
                    v-if="showImportPreview"
                    :file="importFile"
                    @confirm="handleConfirmImport"
                    @cancel="handleCancelImport"
                />
            </div>

            <p v-if="result" class="text-xs text-muted-foreground">{{ result }}</p>
            <ul
                v-if="importWarnings.length"
                data-testid="config-import-warnings"
                class="text-xs text-amber-600 list-disc pl-4"
            >
                <li v-for="(warning, index) in importWarnings" :key="index">{{ warning }}</li>
            </ul>
        </template>
    </div>
</template>
