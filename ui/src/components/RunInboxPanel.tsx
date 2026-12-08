import { useState, useEffect, useCallback } from "react";
import { Button, EmptyState, EmptyStateBody } from "@patternfly/react-core";
import { Table, Tbody, Td, Th, Thead, Tr } from "@patternfly/react-table";
import { type InboxItem, fetchInboxItem, fetchInboxItems } from "../config/api";
import { sseClient, type AxiomSseEvent } from "../config/sse";
import { FromNow } from "./FromNow";
import { InboxItemResponseModal, getInboxItemTitle } from "./InboxItemResponseModal";

/** The most inbox items a single run is expected to have open at once. */
const MAX_ITEMS = 100;

/** Props of {@link RunInboxPanel}. */
export interface RunInboxPanelProps {
    /** The workflow run whose inbox items to show. */
    runId: number;
    /** Called with the number of open items whenever they are (re)loaded. */
    onCountChange?: (count: number) => void;
    /** Called after an item was completed. */
    onCompleted?: () => void;
}

/**
 * Lists the inbox items awaiting input that a workflow run created, and lets the user respond to them.
 */
export function RunInboxPanel({ runId, onCountChange, onCompleted }: RunInboxPanelProps) {
    const [items, setItems] = useState<InboxItem[] | null>(null);
    const [selectedItem, setSelectedItem] = useState<InboxItem | null>(null);

    const load = useCallback(() => {
        fetchInboxItems(1, MAX_ITEMS, { workflowRunId: runId })
            .then((results) => {
                setItems(results.items);
                onCountChange?.(results.totalCount);
            })
            .catch(console.error);
    }, [runId, onCountChange]);

    useEffect(() => { load(); }, [load]);

    useEffect(() => {
        const unsubscribe = sseClient.subscribe((event: AxiomSseEvent) => {
            if (event.type === "inbox-updated") {
                load();
            }
        });
        return unsubscribe;
    }, [load]);

    const openDetail = (item: InboxItem) => {
        fetchInboxItem(item.id).then(setSelectedItem).catch(console.error);
    };

    if (items === null) {
        return <EmptyState><EmptyStateBody>Loading inbox items...</EmptyStateBody></EmptyState>;
    }

    return (
        <>
            {items.length === 0 ? (
                <EmptyState>
                    <EmptyStateBody>This run has no inbox items awaiting input.</EmptyStateBody>
                </EmptyState>
            ) : (
                <Table aria-label="Run inbox items" variant="compact">
                    <Thead>
                        <Tr>
                            <Th>Title</Th>
                            <Th>Node</Th>
                            <Th>Created</Th>
                            <Th screenReaderText="Actions" />
                        </Tr>
                    </Thead>
                    <Tbody>
                        {items.map((item) => (
                            <Tr key={item.id} isClickable onRowClick={() => openDetail(item)}>
                                <Td><strong>{getInboxItemTitle(item)}</strong></Td>
                                <Td>{item.nodeId ?? "—"}</Td>
                                <Td><FromNow date={item.createdOn} /></Td>
                                <Td>
                                    <Button variant="primary" size="sm"
                                        onClick={(e) => { e.stopPropagation(); openDetail(item); }}>
                                        Respond
                                    </Button>
                                </Td>
                            </Tr>
                        ))}
                    </Tbody>
                </Table>
            )}
            <InboxItemResponseModal
                item={selectedItem}
                onClose={() => setSelectedItem(null)}
                onCompleted={() => { setSelectedItem(null); load(); onCompleted?.(); }}
            />
        </>
    );
}
