import { mount } from "@vue/test-utils";
import { computed, defineComponent, h, ref } from "vue";
import { provideSidebarContext } from "../../../../components/ui/sidebar/utils";
import { i18n } from "../../../../i18n";
import { resourceNavGroups } from "../../../../lib/settingsIa";
import ResourceNav from "../ResourceNav.vue";

function mountNav() {
    const Host = defineComponent({
        setup() {
            const open = ref(true);
            provideSidebarContext({
                state: computed(() => (open.value ? "expanded" : "collapsed")),
                open,
                setOpen: (value: boolean) => {
                    open.value = value;
                },
                isMobile: ref(false),
                openMobile: ref(false),
                setOpenMobile: () => {},
                toggleSidebar: () => {
                    open.value = !open.value;
                },
            });
            return () =>
                h(ResourceNav, {
                    groupLabelKey: "resources.navGroup",
                    items: resourceNavGroups(),
                });
        },
    });
    return mount(Host, {
        global: {
            plugins: [i18n],
            stubs: {
                RouterLink: {
                    props: { to: { type: [String, Object], required: false, default: "" } },
                    template: '<a :href="String(to)"><slot /></a>',
                },
            },
        },
        attachTo: document.body,
    });
}

describe("ResourceNav (task-2165 / WUI-007)", () => {
    it("renders available entries with full-foreground contrast and no unavailable badge", () => {
        const wrapper = mountNav();
        for (const id of ["model-templates", "context-templates"]) {
            const entry = wrapper.get(`[data-testid="settings-nav-resource-${id}"]`);
            expect(entry.classes()).toContain("text-foreground");
            expect(entry.classes()).not.toContain("text-muted-foreground");
            expect(entry.element.tagName).toBe("A");
            expect(entry.text()).not.toContain(i18n.global.t("settings.ia.backendGapBadgeGeneric"));
        }
    });

    it("keeps the knowledge gap reachable, badged, and visually secondary", () => {
        const wrapper = mountNav();
        const gap = wrapper.get('[data-testid="settings-nav-resource-knowledge"]');
        expect(gap.attributes("href")).toBe("/resources/knowledge");
        expect(gap.attributes("data-gap-codes")).toBe("G3");
        expect(gap.classes()).toContain("text-muted-foreground");
        expect(gap.classes()).not.toContain("text-foreground");
        expect(gap.text()).toContain(i18n.global.t("settings.ia.backendGapBadgeGeneric"));
    });

    it("does not render the old 'dimmed entries are unavailable' group hint", () => {
        const wrapper = mountNav();
        expect(wrapper.find('[data-testid="settings-nav-gap-hint"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain(i18n.global.t("settings.ia.backendGapHint"));
    });

    it("gives available entries a real icon instead of the hollow Circle fallback", () => {
        const wrapper = mountNav();
        for (const id of [
            "scratchpad",
            "mcp",
            "tool-descriptors",
            "tool-faces",
            "credentials",
            "skills",
            "model-templates",
            "context-templates",
        ]) {
            const entry = wrapper.get(`[data-testid="settings-nav-resource-${id}"]`);
            expect(entry.find("svg").classes()).not.toContain("lucide-circle");
        }
    });
});
