import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import * as api from "../config/api";
import { InboxPage, normalizeInboxFilter } from "./InboxPage";

vi.mock("../config/api", async (importOriginal) => ({
    ...(await importOriginal<typeof import("../config/api")>()),
    fetchInboxItems: vi.fn(),
    fetchInboxItem: vi.fn(),
}));

vi.mock("../utils/workflowDefinitions", () => ({
    fetchAllWorkflowDefinitions: vi.fn().mockResolvedValue([{ id: 4, name: "Release Approval" }]),
}));

vi.mock("../config/sse", () => ({
    sseClient: { subscribe: () => () => {}, onReconnect: () => () => {} },
}));

function renderAt(path: string) {
    render(<MemoryRouter initialEntries={[path]}><InboxPage /></MemoryRouter>);
}

afterEach(() => vi.clearAllMocks());

describe("InboxPage deep link", () => {
    it("opens the task given by ?task=", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        vi.mocked(api.fetchInboxItem).mockResolvedValue({
            id: 5, subjectId: 1, actionType: "review", status: "pending", createdOn: "",
            humanContext: { title: "Approve release" },
        } as api.InboxItem);
        renderAt("/inbox?task=5");
        expect(await screen.findByRole("dialog")).toHaveTextContent("Approve release");
        expect(api.fetchInboxItem).toHaveBeenCalledWith(5);
    });

    it("tolerates an unknown task id", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        vi.mocked(api.fetchInboxItem).mockRejectedValue(new Error("404"));
        renderAt("/inbox?task=77");
        expect(await screen.findByText(/Task #77 was not found/)).toBeInTheDocument();
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });

    it("tolerates a malformed task id", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        renderAt("/inbox?task=abc");
        expect(await screen.findByText(/"abc" was not found/)).toBeInTheDocument();
        expect(api.fetchInboxItem).not.toHaveBeenCalled();
    });
});

describe("InboxPage task description", () => {
    it("renders the description as markdown", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        vi.mocked(api.fetchInboxItem).mockResolvedValue({
            id: 6, subjectId: 1, actionType: "review", status: "pending", createdOn: "",
            humanContext: {
                title: "Review",
                description: "Please **approve** this.\n\n- first item\n- [docs](https://example.com/docs)",
            },
        } as api.InboxItem);
        renderAt("/inbox?task=6");
        const dialog = await screen.findByRole("dialog");
        expect(dialog.querySelector("strong")).toHaveTextContent("approve");
        expect(dialog.querySelectorAll("li")).toHaveLength(2);
        expect(screen.getByRole("link", { name: "docs" })).toHaveAttribute("href", "https://example.com/docs");
        expect(dialog).not.toHaveTextContent("**approve**");
    });

    it("prefers the markdown body over the description", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        vi.mocked(api.fetchInboxItem).mockResolvedValue({
            id: 7, subjectId: 1, actionType: "review", status: "pending", createdOn: "",
            humanContext: {
                title: "Review",
                description: "Plain description",
                body: "## Order 42\n\nPlease **ship** it.",
            },
        } as api.InboxItem);
        renderAt("/inbox?task=7");
        const dialog = await screen.findByRole("dialog");
        expect(dialog.querySelector("h2")).toHaveTextContent("Order 42");
        expect(dialog.querySelector("strong")).toHaveTextContent("ship");
        expect(dialog).not.toHaveTextContent("Plain description");
    });

    it("falls back to the description when the body is blank", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        vi.mocked(api.fetchInboxItem).mockResolvedValue({
            id: 8, subjectId: 1, actionType: "review", status: "pending", createdOn: "",
            humanContext: { title: "Review", description: "Fallback *text*", body: "  " },
        } as api.InboxItem);
        renderAt("/inbox?task=8");
        const dialog = await screen.findByRole("dialog");
        expect(dialog.querySelector("em")).toHaveTextContent("text");
    });

    it("shows inputs in a striped table inside a collapsed section", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        vi.mocked(api.fetchInboxItem).mockResolvedValue({
            id: 9, subjectId: 1, actionType: "review", status: "pending", createdOn: "",
            humanContext: { title: "Review", details: [{ label: "url", value: "https://example.com" }] },
        } as api.InboxItem);
        renderAt("/inbox?task=9");
        await screen.findByRole("dialog");
        const toggle = screen.getByRole("button", { name: "Inputs (1)" });
        expect(screen.queryByRole("grid", { name: "Task inputs" })).toBeNull();
        fireEvent.click(toggle);
        expect(screen.getByRole("grid", { name: "Task inputs" }).className).toContain("pf-m-striped");
        expect(screen.getByRole("link", { name: /example\.com/ })).toHaveAttribute("target", "_blank");
    });
});

describe("InboxPage URL state", () => {
    it("loads the page from the URL", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        renderAt("/inbox?page=2&perPage=50");
        await waitFor(() => expect(api.fetchInboxItems).toHaveBeenCalledWith(2, 50, expect.anything()));
    });
});

describe("InboxPage filters", () => {
    it("passes URL filters to the API", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({ items: [], totalCount: 0 } as
            unknown as api.SearchResults<api.InboxItem>);
        renderAt("/inbox?source=workflow&workflow=4&run=9&subject=3&actionType=Approve&search=zebra&label=a&label=b");
        await waitFor(() => expect(api.fetchInboxItems).toHaveBeenLastCalledWith(1, 20, {
            search: "zebra", source: "workflow", definitionId: 4, workflowRunId: 9, subjectId: 3,
            actionType: "Approve", labels: ["a", "b"],
        }));
        expect(await screen.findByText("No inbox items match the current filters.")).toBeInTheDocument();
    });

    it("shows the workflow and run of an item and filters by workflow on click", async () => {
        vi.mocked(api.fetchInboxItems).mockResolvedValue({
            items: [{
                id: 1, subjectId: 3, subjectName: "Subj", actionType: "Approve", status: "AwaitingInput",
                createdOn: "2026-10-01T00:00:00Z", source: "workflow", workflowRunId: 9,
                workflowDefinitionId: 4, workflowName: "Release Approval",
            }],
            totalCount: 1,
        } as unknown as api.SearchResults<api.InboxItem>);
        renderAt("/inbox");
        expect(await screen.findByRole("link", { name: "#9" })).toHaveAttribute("href", "/runs/9");
        (await screen.findByRole("button", { name: "Filter by workflow: Release Approval" })).click();
        await waitFor(() => expect(api.fetchInboxItems).toHaveBeenLastCalledWith(1, 20,
            expect.objectContaining({ definitionId: 4 })));
    });
});

describe("inbox filter helpers", () => {
    it("rejects non-numeric ids and unknown sources", () => {
        expect(normalizeInboxFilter("run", "abc")).toBeNull();
        expect(normalizeInboxFilter("subject", " 12 ")).toBe("12");
        expect(normalizeInboxFilter("source", "bogus")).toBeNull();
        expect(normalizeInboxFilter("source", "user")).toBe("user");
        expect(normalizeInboxFilter("search", "  ")).toBeNull();
    });
});
