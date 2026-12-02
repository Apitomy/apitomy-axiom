import { type WorkflowDefinition, fetchWorkflowDefinitions } from "../config/api";

/** Page size used by {@link fetchAllWorkflowDefinitions}. */
const DEFINITION_PAGE_SIZE = 100;

/**
 * Loads every workflow definition, following pagination.
 *
 * @returns all workflow definitions
 */
export async function fetchAllWorkflowDefinitions(): Promise<WorkflowDefinition[]> {
    const all: WorkflowDefinition[] = [];
    for (let page = 1; ; page++) {
        const results = await fetchWorkflowDefinitions(page, DEFINITION_PAGE_SIZE);
        all.push(...results.items);
        if (results.items.length < DEFINITION_PAGE_SIZE || all.length >= results.totalCount) {
            return all;
        }
    }
}
