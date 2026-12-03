<script setup lang="ts">
import { onMounted } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { resolveSettingsEntryRedirect } from "../../router/settingsEntry";

const { t } = useI18n();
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
