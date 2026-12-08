/**
 * Dev-only component catalog entry. Vite serves `dev-catalog.html` in development, but production
 * builds only include `index.html`; this module never enters the product router.
 */
import { createApp } from "vue";
import { i18n } from "../../i18n";
import { initColorScheme } from "../../lib/colorScheme";
import ComponentCatalogApp from "./ComponentCatalogApp.vue";
import "../../styles/main.css";

initColorScheme();
createApp(ComponentCatalogApp).use(i18n).mount("#ui-catalog-root");
