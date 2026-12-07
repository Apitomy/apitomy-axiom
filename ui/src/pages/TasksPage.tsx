import { useState, useEffect, useCallback } from "react";
import { Link, useSearchParams } from "react-router-dom";
import {
    Button,
    EmptyState,
    EmptyStateBody,
    Label,
    PageSection,
    Pagination,
    Title,
    Toolbar,
    ToolbarContent,
    ToolbarItem,
} from "@patternfly/react-core";
import { Table, Tbody, Td, Th, Thead, Tr } from "@patternfly/react-table";
import SyncAltIcon from "@patternfly/react-icons/dist/esm/icons/sync-alt-icon";
import BanIcon from "@patternfly/react-icons/dist/esm/icons/ban-icon";
import {
    type ChipFilterCriteria,
    type ChipFilterType,
    ChipFilterInput,
    FilterChips,
} from "@apitomy/common-ui-components";
import { type Task, fetchAllTasks, cancelTask } from "../config/api";
import { ExecutionLogModal } from "../components/ExecutionLogModal";
import { ConfirmDeleteModal } from "../components/ConfirmDeleteModal";
import { LineageModal } from "../components/LineageModal";
import { useListUrlState } from "../hooks/useListUrlState";
import type { ListStateConfig } from "../utils/listUrlState";

const STATUS_COLORS: Record<string, "blue" | "green" | "orange" | "grey" | "red"> = {
    Pending: "blue",
    InProgress: "green",
    AwaitingInput: "orange",
    Completed: "grey",
    Failed: "red",
    Cancelled: "grey",
};

const FILTER_TYPES: ChipFilterType[] = [
    { value: "actionType", label: "Action Type", testId: "task-filter-actionType" },
    { value: "status", label: "Status", testId: "task-filter-status" },
];

const LIST_CONFIG: ListStateConfig = { filterTypes: FILTER_TYPES, multiValueFilters: new Set<string>(["status"]) };

export function TasksPage() {
    const [tasks, setTasks] = useState<Task[]>([]);
    const [totalCount, setTotalCount] = useState(0);
    const [loading, setLoading] = useState(true);

    const { filters, page, perPage, setFilters, setPage, setPerPage } = useListUrlState(LIST_CONFIG);

    // Execution log modal
    const [isLogModalOpen, setIsLogModalOpen] = useState(false);
    const [logSubjectId, setLogSubjectId] = useState<number | null>(null);
    const [logTaskId, setLogTaskId] = useState<number | null>(null);

    // Cancel confirmation modal
    const [cancelTarget, setCancelTarget] = useState<Task | null>(null);

    // Lineage modal; `?taskId=` (used by lineage links) opens it for that task.
    const [searchParams, setSearchParams] = useSearchParams();
    const lineageTaskId = searchParams.get("taskId");
    const setLineageTaskId = (taskId: number | null) => {
        setSearchParams((prev) => {
            const next = new URLSearchParams(prev);
            if (taskId == null) next.delete("taskId"); else next.set("taskId", String(taskId));
            return next;
        }, { replace: true });
    };

    const filterActionType = filters.find((f) => f.filterBy.value === "actionType")?.filterValue;
    const filterStatus = filters
        .filter((f) => f.filterBy.value === "status")
        .map((f) => f.filterValue)
        .join(",");
    const isFiltered = filters.length > 0;

    const loadData = useCallback(() => {
        setLoading(true);
        fetchAllTasks(
            page, perPage,
            filterActionType || undefined,
            filterStatus || undefined
        )
            .then((results) => {
                setTasks(results.items);
                setTotalCount(results.totalCount);
            })
            .catch(console.error)
            .finally(() => setLoading(false));
    }, [page, perPage, filterActionType, filterStatus]);

    useEffect(() => { loadData(); }, [loadData]);

    const onAddFilterCriteria = (criteria: ChipFilterCriteria) => {
        if (!criteria.filterValue) return;
        const updated = filters.filter((f) =>
            !(f.filterBy.value === criteria.filterBy.value && f.filterValue === criteria.filterValue));
        if (criteria.filterBy.value === "actionType") {
            // Single-value filter: replace existing
            const withoutSame = updated.filter((f) => f.filterBy.value !== criteria.filterBy.value);
            withoutSame.push(criteria);
            setFilters(withoutSame);
        } else {
            // Multi-value filter (status): accumulate
            updated.push(criteria);
            setFilters(updated);
        }
    };

    const onRemoveFilterCriteria = (criteria: ChipFilterCriteria) => {
        setFilters(filters.filter((f) =>
            !(f.filterBy.value === criteria.filterBy.value && f.filterValue === criteria.filterValue)));
    };

    const onClearAllFilters = () => {
        setFilters([]);
    };

    const handleViewLog = (subjectId: number, taskId: number) => {
        setLogSubjectId(subjectId);
        setLogTaskId(taskId);
        setIsLogModalOpen(true);
    };

    const handleCancel = (task: Task) => {
        setCancelTarget(task);
    };

    const confirmCancel = () => {
        if (cancelTarget) {
            cancelTask(cancelTarget.subjectId, cancelTarget.id)
                .then(loadData)
                .catch(console.error);
            setCancelTarget(null);
        }
    };

    const isActive = (status: string) =>
        status === "InProgress" || status === "AwaitingInput" || status === "Pending";

    return (
        <PageSection>
            <Title headingLevel="h1" size="lg" style={{ marginBottom: "16px" }}>
                Tasks
            </Title>

            <Toolbar>
                <ToolbarContent>
                    <ToolbarItem>
                        <ChipFilterInput
                            filterTypes={FILTER_TYPES}
                            onAddCriteria={onAddFilterCriteria} />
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
                            <FilterChips
                                criteria={filters}
                                onClearAllCriteria={onClearAllFilters}
                                onRemoveCriteria={onRemoveFilterCriteria} />
                        </ToolbarItem>
                    </ToolbarContent>
                </Toolbar>
            )}

            <div>
                {loading ? (
                    <EmptyState>
                        <EmptyStateBody>Loading tasks...</EmptyStateBody>
                    </EmptyState>
                ) : tasks.length === 0 ? (
                    <EmptyState>
                        <EmptyStateBody>
                            {isFiltered
                                ? "No tasks match the current filters."
                                : "No tasks recorded yet."}
                        </EmptyStateBody>
                    </EmptyState>
                ) : (
                    <Table aria-label="Tasks" variant="compact">
                        <Thead>
                            <Tr>
                                <Th>#</Th>
                                <Th>Action Type</Th>
                                <Th>Subject</Th>
                                <Th>Status</Th>
                                <Th>Created By</Th>
                                <Th>Model</Th>
                                <Th>Created</Th>
                                <Th>Completed</Th>
                                <Th screenReaderText="Actions" />
                            </Tr>
                        </Thead>
                        <Tbody>
                            {tasks.map((task) => (
                                <Tr key={task.id}>
                                    <Td>{task.id}</Td>
                                    <Td>{task.actionType}</Td>
                                    <Td>
                                        <Link to={`/subjects/${task.subjectId}`}>
                                            Subject #{task.subjectId}
                                        </Link>
                                    </Td>
                                    <Td>
                                        <Label isCompact color={STATUS_COLORS[task.status] || "grey"}
                                            style={{ cursor: "pointer" }}
                                            onClick={() => {
                                                const already = filters.some((f) =>
                                                    f.filterBy.value === "status" && f.filterValue === task.status);
                                                if (!already) {
                                                    const statusType = FILTER_TYPES.find((t) => t.value === "status")!;
                                                    setFilters([...filters, { filterBy: statusType, filterValue: task.status }]);
                                                }
                                            }}>
                                            {task.status}
                                        </Label>
                                    </Td>
                                    <Td>{task.createdBy}</Td>
                                    <Td dataLabel="Model">{task.actualModel || "—"}</Td>
                                    <Td style={{ whiteSpace: "nowrap" }}>
                                        {new Date(task.createdOn).toLocaleString()}
                                    </Td>
                                    <Td style={{ whiteSpace: "nowrap" }}>
                                        {task.completedOn
                                            ? new Date(task.completedOn).toLocaleString()
                                            : "—"}
                                    </Td>
                                    <Td>
                                        <Button variant="link" isInline
                                            data-testid={`task-lineage-${task.id}`}
                                            style={{ marginRight: "8px" }}
                                            onClick={() => setLineageTaskId(task.id)}>
                                            Lineage
                                        </Button>
                                        {(task.status === "Completed" || task.status === "Failed") && (
                                            <Button variant="link" isInline
                                                onClick={() => handleViewLog(task.subjectId, task.id)}>
                                                View Log
                                            </Button>
                                        )}
                                        {isActive(task.status) && (
                                            <Button variant="link" isInline isDanger
                                                icon={<BanIcon />}
                                                onClick={() => handleCancel(task)}>
                                                Cancel
                                            </Button>
                                        )}
                                    </Td>
                                </Tr>
                            ))}
                        </Tbody>
                    </Table>
                )}
            </div>

            <ExecutionLogModal
                isOpen={isLogModalOpen}
                subjectId={logSubjectId}
                taskId={logTaskId}
                onClose={() => setIsLogModalOpen(false)}
            />

            <LineageModal entityType="task" id={lineageTaskId}
                title={`Lineage of task #${lineageTaskId}`}
                onClose={() => setLineageTaskId(null)} />

            <ConfirmDeleteModal isOpen={cancelTarget !== null} title="Cancel Task"
                onConfirm={confirmCancel} onCancel={() => setCancelTarget(null)}
                confirmLabel="Cancel Task">
                {cancelTarget && `Cancel task #${cancelTarget.id} (${cancelTarget.actionType})?`}
            </ConfirmDeleteModal>
        </PageSection>
    );
}
