import { useState, useEffect, useCallback, useMemo } from "react";
import { Link, useSearchParams } from "react-router-dom";
import {
    Alert,
    AlertActionCloseButton,
    Button,
    EmptyState,
    EmptyStateBody,
    PageSection,
    Pagination,
    Title,
    Toolbar,
    ToolbarContent,
    ToolbarItem,
} from "@patternfly/react-core";
import {
    type ChipFilterCriteria,
    type ChipFilterType,
    ChipFilterInput,
    FilterChips,
} from "@apitomy/common-ui-components";
import { Table, Tbody, Td, Th, Thead, Tr } from "@patternfly/react-table";
import SyncAltIcon from "@patternfly/react-icons/dist/esm/icons/sync-alt-icon";
import {
    type InboxFilters,
    type InboxItem,
    type WorkflowDefinition,
    fetchInboxItems,
    fetchInboxItem,
} from "../config/api";
import { sseClient, type AxiomSseEvent } from "../config/sse";
import { FromNow } from "../components/FromNow";
import { InboxItemResponseModal, getInboxItemTitle } from "../components/InboxItemResponseModal";
import { useListUrlState } from "../hooks/useListUrlState";
import { fetchAllWorkflowDefinitions } from "../utils/workflowDefinitions";
import type { ListStateConfig } from "../utils/listUrlState";

/** Options of the Source filter. */
const SOURCE_OPTIONS = [
    { value: "workflow", label: "Workflow" },
    { value: "user", label: "Manual" },
];

/**
 * Builds the filter types for the inbox list. When workflow definitions are known, the Workflow filter offers
 * them as a select (value = definition id, label = name); otherwise it falls back to free text (an id).
 *
 * @param definitions the known workflow definitions, or null while they are loading
 * @returns the filter types
 */
export function buildInboxFilterTypes(definitions: WorkflowDefinition[] | null): ChipFilterType[] {
    return [
        { value: "search", label: "Title", testId: "inbox-filter-search" },
        { value: "source", label: "Source", testId: "inbox-filter-source", options: SOURCE_OPTIONS },
        {
            value: "workflow", label: "Workflow", testId: "inbox-filter-workflow",
            options: definitions?.map((d) => ({ value: String(d.id), label: d.name || `Workflow #${d.id}` })),
        },
        { value: "run", label: "Run ID", testId: "inbox-filter-run" },
        { value: "subject", label: "Subject ID", testId: "inbox-filter-subject" },
        { value: "actionType", label: "Action Type", testId: "inbox-filter-action-type" },
        { value: "label", label: "Subject Label", testId: "inbox-filter-label" },
    ];
}

/** Filter types that can appear several times (each value is an extra condition); the others replace. */
const MULTI_VALUE_FILTERS: ReadonlySet<string> = new Set<string>(["label"]);

/**
 * Normalises a filter value typed by the user, or returns null when it is not valid for the filter type.
 *
 * @param type the filter type value
 * @param raw the typed value
 * @returns the value to filter by, or null
 */
export function normalizeInboxFilter(type: string, raw: string): string | null {
    const value: string = raw.trim();
    if (!value) {
        return null;
    }
    switch (type) {
        case "workflow":
        case "run":
        case "subject":
            return /^\d+$/.test(value) ? value : null;
        case "source":
            return SOURCE_OPTIONS.some((o) => o.value === value) ? value : null;
        default:
            return value;
    }
}

/**
 * Converts the filter chips of the inbox page into API filters.
 *
 * @param filters the filter chips
 * @returns the API filters
 */
export function toInboxFilters(filters: ChipFilterCriteria[]): InboxFilters {
    const valueOf = (type: string): string | undefined =>
        filters.find((f) => f.filterBy.value === type)?.filterValue;
    const toNumber = (value: string | undefined): number | undefined =>
        value === undefined ? undefined : Number(value);
    return {
        search: valueOf("search"),
        source: valueOf("source"),
        definitionId: toNumber(valueOf("workflow")),
        workflowRunId: toNumber(valueOf("run")),
        subjectId: toNumber(valueOf("subject")),
        actionType: valueOf("actionType"),
        labels: filters.filter((f) => f.filterBy.value === "label").map((f) => f.filterValue),
    };
}

/**
 * Lists inbox items awaiting human input, filtered using filter chips. Clicking a row opens the response form.
 */
export function InboxPage() {
    const [items, setItems] = useState<InboxItem[]>([]);
    const [totalCount, setTotalCount] = useState(0);
    const [loading, setLoading] = useState(true);
    const [loadedDefinitions, setLoadedDefinitions] = useState<WorkflowDefinition[] | null>(null);
    const filterTypes: ChipFilterType[] = useMemo(
        () => buildInboxFilterTypes(loadedDefinitions), [loadedDefinitions]);
    const listConfig: ListStateConfig = useMemo(
        () => ({ filterTypes, multiValueFilters: MULTI_VALUE_FILTERS }), [filterTypes]);
    const { filters, page, perPage, setFilters, setPage, setPerPage } = useListUrlState(listConfig);
    const [selectedItem, setSelectedItem] = useState<InboxItem | null>(null);

    useEffect(() => {
        let cancelled = false;
        fetchAllWorkflowDefinitions()
            .then((all) => { if (!cancelled) setLoadedDefinitions(all); })
            .catch(console.error);
        return () => { cancelled = true; };
    }, []);

    const isFiltered: boolean = filters.length > 0;
    // A stable key so the loader only changes when the effective filters change.
    const filtersKey: string = JSON.stringify(toInboxFilters(filters));

    const loadData = useCallback(() => {
        setLoading(true);
        fetchInboxItems(page, perPage, JSON.parse(filtersKey) as InboxFilters)
            .then((results) => {
                setItems(results.items);
                setTotalCount(results.totalCount);
            })
            .catch(console.error)
            .finally(() => setLoading(false));
    }, [page, perPage, filtersKey]);

    useEffect(() => { loadData(); }, [loadData]);

    // SSE: auto-refresh on inbox changes
    useEffect(() => {
        const unsubscribe = sseClient.subscribe((event: AxiomSseEvent) => {
            if (event.type === "inbox-updated" || event.type === "task-updated") {
                loadData();
            }
        });
        return unsubscribe;
    }, [loadData]);

    const openDetail = (item: InboxItem) => {
        // Fetch full detail (may include enriched data)
        fetchInboxItem(item.id).then(setSelectedItem).catch(console.error);
    };

    // Deep link: /inbox?task=<id> opens that task. Unknown or completed ids show a notice instead.
    const [searchParams, setSearchParams] = useSearchParams();
    const deepLinkTask = searchParams.get("task");
    const [deepLinkError, setDeepLinkError] = useState<string | null>(null);
    useEffect(() => {
        if (!deepLinkTask) return;
        const id = Number(deepLinkTask);
        if (!Number.isInteger(id) || id <= 0) {
            setDeepLinkError(`Task "${deepLinkTask}" was not found.`);
            return;
        }
        let cancelled = false;
        fetchInboxItem(id)
            .then((detail) => {
                if (cancelled) return;
                setDeepLinkError(null);
                setSelectedItem(detail);
            })
            .catch(() => {
                if (!cancelled) setDeepLinkError(`Task #${id} was not found or no longer needs input.`);
            });
        return () => { cancelled = true; };
    }, [deepLinkTask]);

    const clearDeepLink = () => {
        if (searchParams.has("task")) {
            setSearchParams((prev) => {
                const next = new URLSearchParams(prev);
                next.delete("task");
                return next;
            }, { replace: true });
        }
    };

    const closeDetail = () => {
        clearDeepLink();
        setSelectedItem(null);
    };

    const onAddFilterCriteria = (criteria: ChipFilterCriteria) => {
        const type: string = criteria.filterBy.value;
        const value: string | null = normalizeInboxFilter(type, criteria.filterValue);
        if (value === null) {
            return;
        }
        const kept: ChipFilterCriteria[] = MULTI_VALUE_FILTERS.has(type)
            ? filters.filter((f) => !(f.filterBy.value === type && f.filterValue === value))
            : filters.filter((f) => f.filterBy.value !== type);
        const label: string | undefined = criteria.filterBy.options?.find((o) => o.value === value)?.label;
        setFilters([...kept, label && label !== value
            ? { filterBy: criteria.filterBy, filterValue: value, filterLabel: label }
            : { filterBy: criteria.filterBy, filterValue: value }]);
    };

    const addFilter = (type: string, value: string) => {
        const filterBy: ChipFilterType | undefined = filterTypes.find((t) => t.value === type);
        if (filterBy) {
            onAddFilterCriteria({ filterBy, filterValue: value });
        }
    };

    const onRemoveFilterCriteria = (criteria: ChipFilterCriteria) => {
        setFilters(filters.filter((f) =>
            !(f.filterBy.value === criteria.filterBy.value && f.filterValue === criteria.filterValue)));
    };

    return (
        <PageSection>
            <Title headingLevel="h1" size="lg" style={{ marginBottom: "16px" }}>
                Inbox
            </Title>

            {deepLinkError && (
                <Alert variant="warning" isInline title={deepLinkError} style={{ marginBottom: "16px" }}
                       actionClose={<AlertActionCloseButton
                           onClose={() => { setDeepLinkError(null); clearDeepLink(); }} />} />
            )}

            <Toolbar>
                <ToolbarContent>
                    <ToolbarItem>
                        <ChipFilterInput filterTypes={filterTypes} onAddCriteria={onAddFilterCriteria} />
                    </ToolbarItem>
                    <ToolbarItem>
                        <Button variant="control" aria-label="Refresh" onClick={loadData}>
                            <SyncAltIcon />
                        </Button>
                    </ToolbarItem>
                    <ToolbarItem variant="pagination" align={{ default: "alignEnd" }}>
                        <Pagination
                            itemCount={totalCount}
                            page={page}
                            perPage={perPage}
                            onSetPage={(_e, p) => setPage(p)}
                            onPerPageSelect={(_e, pp) => setPerPage(pp)}
                            isCompact
                        />
                    </ToolbarItem>
                </ToolbarContent>
            </Toolbar>
            {isFiltered && (
                <Toolbar>
                    <ToolbarContent>
                        <ToolbarItem>
                            <FilterChips criteria={filters} onClearAllCriteria={() => setFilters([])}
                                onRemoveCriteria={onRemoveFilterCriteria} />
                        </ToolbarItem>
                    </ToolbarContent>
                </Toolbar>
            )}

            <div>
                {loading ? (
                    <EmptyState>
                        <EmptyStateBody>Loading inbox...</EmptyStateBody>
                    </EmptyState>
                ) : items.length === 0 ? (
                    <EmptyState>
                        <EmptyStateBody>
                            {isFiltered
                                ? "No inbox items match the current filters."
                                : "No tasks need your attention. When AI agents need your input, "
                                    + "tasks will appear here."}
                        </EmptyStateBody>
                    </EmptyState>
                ) : (
                    <Table aria-label="Inbox items" variant="compact">
                        <Thead>
                            <Tr>
                                <Th>Title</Th>
                                <Th>Subject</Th>
                                <Th>Workflow</Th>
                                <Th>Run</Th>
                                <Th>Created</Th>
                                <Th screenReaderText="Actions" />
                            </Tr>
                        </Thead>
                        <Tbody>
                            {items.map((item) => (
                                <Tr key={item.id} isClickable onRowClick={() => openDetail(item)}>
                                    <Td>
                                        <strong>{getInboxItemTitle(item)}</strong>
                                    </Td>
                                    <Td>
                                        <Link
                                            to={`/subjects/${item.subjectId}`}
                                            onClick={(e) => e.stopPropagation()}
                                        >
                                            {item.subjectName || `Subject #${item.subjectId}`}
                                        </Link>
                                    </Td>
                                    <Td>
                                        {item.workflowRunId != null ? (
                                            item.workflowDefinitionId != null && (
                                                <Button variant="link" isInline
                                                    aria-label={`Filter by workflow: ${item.workflowName}`}
                                                    onClick={(e) => {
                                                        e.stopPropagation();
                                                        addFilter("workflow", String(item.workflowDefinitionId));
                                                    }}>
                                                    {item.workflowName || `Workflow #${item.workflowDefinitionId}`}
                                                </Button>
                                            )
                                        ) : (
                                            <span style={{ color: "var(--pf-t--global--text--color--subtle)" }}>
                                                Manual
                                            </span>
                                        )}
                                    </Td>
                                    <Td style={{ whiteSpace: "nowrap" }}>
                                        {item.workflowRunId != null && (
                                            <Link to={`/runs/${item.workflowRunId}`}
                                                onClick={(e) => e.stopPropagation()}>
                                                #{item.workflowRunId}
                                            </Link>
                                        )}
                                    </Td>
                                    <Td>
                                        <FromNow date={item.createdOn} />
                                    </Td>
                                    <Td>
                                        <Button
                                            variant="primary"
                                            size="sm"
                                            onClick={(e) => {
                                                e.stopPropagation();
                                                openDetail(item);
                                            }}
                                        >
                                            Respond
                                        </Button>
                                    </Td>
                                </Tr>
                            ))}
                        </Tbody>
                    </Table>
                )}
            </div>

            <InboxItemResponseModal
                item={selectedItem}
                onClose={closeDetail}
                onCompleted={() => { closeDetail(); loadData(); }}
            />
        </PageSection>
    );
}
