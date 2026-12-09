<script setup lang="ts">
import { useI18n } from "vue-i18n";
import {
    TEMPLATE_FIELD_HELP_DESCRIPTION_KEYS,
    TEMPLATE_FIELD_HELP_KEYS,
    TEMPLATE_FIELD_HELP_LABEL_KEYS,
    XH_VARIABLE_HELP,
} from "./templateFieldHelp";

const { t } = useI18n();

function slotToken(name: string): string {
    return "${xh." + name + "}";
}
</script>

<template>
    <details
        data-testid="model-template-help"
        class="rounded-md border bg-muted/20 px-3 py-2 text-xs"
    >
        <summary class="cursor-pointer select-none font-medium">
            {{ t("resources.modelTemplates.help.title") }}
        </summary>

        <section class="mt-3 space-y-2">
            <h4 class="font-medium">{{ t("resources.modelTemplates.help.fieldsTitle") }}</h4>
            <dl class="grid gap-2 sm:grid-cols-2">
                <div
                    v-for="key in TEMPLATE_FIELD_HELP_KEYS"
                    :key="key"
                    class="rounded border bg-background px-2 py-1.5"
                >
                    <dt class="flex flex-wrap items-baseline gap-1.5">
                        <code class="font-mono text-[11px]">{{ key }}</code>
                        <span class="font-medium">
                            {{ t(TEMPLATE_FIELD_HELP_LABEL_KEYS[key]) }}
                        </span>
                    </dt>
                    <dd class="mt-1 leading-relaxed text-muted-foreground">
                        {{ t(TEMPLATE_FIELD_HELP_DESCRIPTION_KEYS[key]) }}
                    </dd>
                </div>
            </dl>
        </section>

        <section class="mt-3 space-y-2">
            <h4 class="font-medium">{{ t("resources.modelTemplates.help.variablesTitle") }}</h4>
            <ul class="space-y-2">
                <li
                    v-for="variable in XH_VARIABLE_HELP"
                    :key="variable.name"
                    class="rounded border bg-background px-2 py-1.5"
                >
                    <div class="flex flex-wrap items-center gap-2">
                        <code class="font-mono text-[11px] text-primary">{{
                            slotToken(variable.name)
                        }}</code>
                        <span class="text-muted-foreground">
                            {{ t("resources.modelTemplates.help.typeLabel") }}: {{ variable.type }}
                        </span>
                        <span class="text-muted-foreground">
                            {{ t("resources.modelTemplates.help.classLabel") }}:
                            {{ variable.cpClass }}
                        </span>
                    </div>
                    <p class="mt-1 leading-relaxed">{{ t(variable.descriptionKey) }}</p>
                    <p class="mt-0.5 leading-relaxed text-muted-foreground">
                        {{ t("resources.modelTemplates.help.sampleLabel") }}:
                        <code class="font-mono text-[11px]">{{ variable.sample }}</code>
                    </p>
                    <p class="mt-0.5 leading-relaxed text-muted-foreground">
                        {{ t("resources.modelTemplates.help.positionLabel") }}:
                        {{ t(variable.positionKey) }}
                    </p>
                </li>
            </ul>
        </section>
    </details>
</template>
