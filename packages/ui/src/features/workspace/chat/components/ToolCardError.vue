<script setup lang="ts">
/**
 * Shared error block for the dedicated cards. Only the test id
 * differs; the visual treatment is identical by spec.
 */
defineProps<{ error: string; testid: string }>();
</script>

<template>
    <div class="font-mono" :data-testid="testid">
        <div class="mb-1 font-medium text-destructive">Error</div>
        <pre class="rounded bg-background p-2 whitespace-pre-wrap break-all text-destructive">{{
            error
        }}</pre>
    </div>
</template>
