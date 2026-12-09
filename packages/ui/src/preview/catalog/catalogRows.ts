import { COMPONENT_CATALOG } from "./component-catalog.generated";

export type CatalogStatus = "canonical" | "bare-control" | "not-indexed";

export interface CatalogRow {
    name: string;
    path: string;
    usageCount: number;
    usedBy: string[];
    indexed: boolean;
    nativeControls: string[];
    hasLivePreview: boolean;
    status: CatalogStatus;
    category: string;
    categoryDescriptionKey: string;
}

/** Flatten the generated category projection once; both the dev entry and the product page read it. */
export function catalogRows(): CatalogRow[] {
    return COMPONENT_CATALOG.categories.flatMap((category) =>
        category.components.map((component) => ({
            ...component,
            category: category.id,
            categoryDescriptionKey: category.descriptionKey,
        })),
    );
}

export function catalogStatusCounts(): Record<CatalogStatus, number> {
    return COMPONENT_CATALOG.summary.statuses;
}
