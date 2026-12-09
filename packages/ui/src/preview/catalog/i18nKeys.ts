/**
 * Stable i18n key segments for the component catalog.
 *
 * The generated catalog carries category ids, not locale text (task: the catalog must be
 * readable in the product WebUI, where hardcoded Chinese descriptions would violate the UI
 * i18n contract). These two helpers are the single naming convention shared by the generator
 * and the view; the generator writes the description key per category and the view resolves
 * it against `catalog.descriptions`.
 */
export function catalogCategoryDescriptionKey(category: string): string {
    return `catalog.descriptions.${category}`;
}

export function catalogCategoryLabelKey(category: string): string {
    return `catalog.categories.${category}`;
}
