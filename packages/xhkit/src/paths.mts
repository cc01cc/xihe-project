import path from "node:path";
import { fileURLToPath } from "node:url";

export const SRC_ROOT = path.dirname(fileURLToPath(import.meta.url));
export const XHKIT_ROOT = path.resolve(SRC_ROOT, "..");
export const PACKAGES_ROOT = path.resolve(XHKIT_ROOT, "..");
export const A03_ROOT = path.resolve(PACKAGES_ROOT, "..");
export const WORKSPACE_ROOT = path.resolve(A03_ROOT, "..");
export const UI_ROOT = path.join(PACKAGES_ROOT, "ui");
export const GATES_ROOT = path.join(SRC_ROOT, "gates");
