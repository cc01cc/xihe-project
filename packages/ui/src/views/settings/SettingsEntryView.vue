<script setup lang="ts">
import { onMounted } from "vue";
import { useT } from "@/i18n/useT";
import { useRouter } from "vue-router";
import { resolveSettingsEntryRedirect } from "../../router/settingsEntry";

const t = useT();
const router = useRouter();

onMounted(async () => {
    await router.replace(await resolveSettingsEntryRedirect());
});
</script>

<template>
    <div class="px-6 py-8 text-sm text-muted-foreground" role="status">
        {{ t("settings.ia.domainLoading") }}
    </div>
</template>
