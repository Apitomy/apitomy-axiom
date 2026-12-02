import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";
import { Route, Routes } from "react-router-dom";
import { WorkflowRunDetailPage } from "./WorkflowRunDetailPage";
import * as api from "../config/api";
import { renderWithRouter } from "../test/renderWithRouter";

vi.mock("../config/api", () => ({
    getWorkflowRun: vi.fn().mockResolvedValue({
        runId: 7, subjectId: 3, subjectName: "EricWittmann/cb-test-project#12", title: "Run seven",
        status: "completed", definitionId: 1, definitionName: "Apitomy Renovate PR Auto-Merge",
        definitionVersion: 4, startedOn: "2026-10-01T00:00:00Z", labels: [], inputs: {}, workflowContent: null, instance: null,
    }),
    fetchSubjectTasks: vi.fn().mockResolvedValue([]),
    fetchInboxItems: vi.fn().mockResolvedValue({ items: [], totalCount: 0 }),
    fetchInboxItem: vi.fn(),
    completeInboxItem: vi.fn().mockResolvedValue(undefined),
    cancelWorkflowRun: vi.fn(),
    setWorkflowRunLabels: vi.fn(),
    generateWorkflowRunAiSummary: vi.fn(),
}));
vi.mock("../config/sse", () => ({ sseClient: { subscribe: vi.fn(() => () => {}) } }));
vi.mock("@apitomy/flow-ui", () => ({ WorkflowViewer: () => <div data-testid="workflow-viewer" /> }));
vi.mock("../components/TraceGraph", () => ({ TraceGraph: () => null }));
vi.mock("../components/LineagePanel", () => ({ LineagePanel: () => null }));
vi.mock("../components/WorkflowStepTimeline", () => ({ WorkflowStepTimeline: () => null }));

describe("WorkflowRunDetailPage", () => {
    it("lists the Diagram tab first and opens on it", async () => {
        renderWithRouter(
            <Routes><Route path="/runs/:runId" element={<WorkflowRunDetailPage />} /></Routes>,
            "/runs/7");
        const tabs = await screen.findAllByRole("tab");
        expect(tabs.map((t) => t.textContent)).toEqual(
            ["Diagram", "Overview", "Timeline", "Execution Trace", "Lineage", "Inbox"]);
        expect(tabs[0]).toHaveAttribute("aria-selected", "true");
    });

    it("shows the overview as a form with links to the subject and workflow by full name", async () => {
        const { container } = renderWithRouter(
            <Routes><Route path="/runs/:runId" element={<WorkflowRunDetailPage />} /></Routes>,
            "/runs/7");
        await userEvent.click(await screen.findByRole("tab", { name: "Overview" }));
        expect(container.querySelector("form.pf-v6-c-form")).not.toBeNull();
        const subject = screen.getByRole("link", { name: "EricWittmann/cb-test-project#12" });
        expect(subject).toHaveAttribute("href", "/subjects/3");
        const workflow = screen.getByRole("link", { name: "Apitomy Renovate PR Auto-Merge" });
        expect(workflow).toHaveAttribute("href", "/components/workflows/1");
        const form = container.querySelector("form") as HTMLElement;
        expect(within(form).getByText("Run seven")).toBeInTheDocument();
        expect(within(form).getByText(/version 4/)).toBeInTheDocument();
    });

    it("shows the AI summary of a finished run", async () => {
        vi.mocked(api.getWorkflowRun).mockResolvedValueOnce({
            runId: 10, subjectId: 3, subjectName: "Subj", status: "completed", definitionId: 1,
            definitionName: "Flow", definitionVersion: 2, startedOn: "2026-10-01T00:00:00Z",
            labels: [], inputs: {}, workflowContent: null,
            aiSummary: { status: "ready", headline: "Triaged 14 issues", engine: "claude-code" },
        } as never);
        renderWithRouter(
            <Routes><Route path="/runs/:runId" element={<WorkflowRunDetailPage />} /></Routes>,
            "/runs/10");
        expect(await screen.findByText("Triaged 14 issues")).toBeInTheDocument();
    });

    it("names an untitled run after its subject and workflow, and omits the title field", async () => {
        vi.mocked(api.getWorkflowRun).mockResolvedValueOnce({
            runId: 8, subjectId: 3, subjectName: "Subj", status: "running", definitionId: 1,
            definitionName: "Flow", definitionVersion: 2, startedOn: "2026-10-01T00:00:00Z",
            labels: [], inputs: {}, workflowContent: null,
        } as never);
        renderWithRouter(
            <Routes><Route path="/runs/:runId" element={<WorkflowRunDetailPage />} /></Routes>,
            "/runs/8");
        expect(await screen.findByRole("heading", { name: /Subj — Flow v2/ })).toBeInTheDocument();
        await userEvent.click(screen.getByRole("tab", { name: "Overview" }));
        expect(screen.queryByText("Title")).toBeNull();
    });

    it("shows the run's labels and saves edited labels", async () => {
        vi.mocked(api.getWorkflowRun).mockResolvedValueOnce({
            runId: 9, subjectId: 3, subjectName: "Subj", status: "running", definitionId: 1,
            definitionName: "Flow", definitionVersion: 2, startedOn: "2026-10-01T00:00:00Z",
            labels: ["trigger:manual"], inputs: {}, workflowContent: null,
        } as never);
        vi.mocked(api.setWorkflowRunLabels).mockResolvedValue(["trigger:manual", "urgent"]);
        renderWithRouter(
            <Routes><Route path="/runs/:runId" element={<WorkflowRunDetailPage />} /></Routes>,
            "/runs/9");
        await userEvent.click(await screen.findByRole("tab", { name: "Overview" }));
        expect(screen.getByText("trigger:manual")).toBeInTheDocument();
        await userEvent.click(screen.getByRole("button", { name: "Edit labels" }));
        const dialog = await screen.findByRole("dialog");
        await userEvent.type(within(dialog).getByRole("textbox"), "urgent{Enter}");
        await userEvent.click(within(dialog).getByRole("button", { name: "Save" }));
        expect(api.setWorkflowRunLabels).toHaveBeenCalledWith(9, ["trigger:manual", "urgent"]);
        expect(await screen.findByText("urgent")).toBeInTheDocument();
    });

    it("lists the run's inbox items in the Inbox tab and completes one", async () => {
        const item = {
            id: 42, subjectId: 3, actionType: "Approve", status: "AwaitingInput", createdOn: "2026-10-01T00:00:00Z",
            nodeId: "ht1", workflowRunId: 7, humanContext: { title: "Approve the release" },
            outputSchema: { fields: [{ name: "approved", type: "boolean", label: "Approve?", required: false }] },
        } as api.InboxItem;
        vi.mocked(api.fetchInboxItems).mockResolvedValue(
            { items: [item], totalCount: 1 } as unknown as api.SearchResults<api.InboxItem>);
        vi.mocked(api.fetchInboxItem).mockResolvedValue(item);
        renderWithRouter(
            <Routes><Route path="/runs/:runId" element={<WorkflowRunDetailPage />} /></Routes>,
            "/runs/7");
        const tab = await screen.findByRole("tab", { name: /Inbox/ });
        expect(await within(tab).findByText("1")).toBeInTheDocument();
        await userEvent.click(tab);
        expect(api.fetchInboxItems).toHaveBeenCalledWith(1, 100, { workflowRunId: 7 });
        await userEvent.click(await screen.findByRole("button", { name: "Respond" }));
        const dialog = await screen.findByRole("dialog");
        expect(dialog).toHaveTextContent("Approve the release");
        vi.mocked(api.fetchInboxItems).mockResolvedValue(
            { items: [], totalCount: 0 } as unknown as api.SearchResults<api.InboxItem>);
        await userEvent.click(within(dialog).getByRole("button", { name: "Submit Response" }));
        expect(api.completeInboxItem).toHaveBeenCalledWith(42, { approved: false });
        expect(await screen.findByText("This run has no inbox items awaiting input.")).toBeInTheDocument();
    });
});
