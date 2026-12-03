import { screen, waitFor, within } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { ToolsPage } from "./ToolsPage";
import { renderWithRouter } from "../test/renderWithRouter";
import * as api from "../config/api";

vi.mock("../config/api", () => ({
    fetchTools: vi.fn(),
    createTool: vi.fn(),
    deleteTool: vi.fn(),
}));

beforeEach(() => {
    vi.mocked(api.fetchTools).mockReset().mockResolvedValue({
        items: [], totalCount: 0, page: 1, limit: 20,
    } as never);
});

describe("ToolsPage", () => {
    it("loads filters and page from the URL", async () => {
        renderWithRouter(<ToolsPage />, "/?name=git&labels=a&labels=b&page=2");
        await waitFor(() => expect(api.fetchTools).toHaveBeenCalledWith(2, 20, "git", "a,b"));
        expect(screen.getByText("Filters")).toBeInTheDocument();
    });
});

describe("ToolsPage create dialog", () => {
    it("creates a tool with a starter script template", async () => {
        const { default: userEvent } = await import("@testing-library/user-event");
        vi.mocked(api.createTool).mockResolvedValueOnce({ id: 9, name: "my-tool" } as never);
        renderWithRouter(<ToolsPage />, "/");
        await userEvent.click(await screen.findByRole("button", { name: /Create Tool/ }));
        await userEvent.type(within(screen.getByRole("dialog")).getByRole("textbox", { name: /Name/ }), "my-tool");
        await userEvent.click(screen.getByRole("button", { name: "Create" }));
        await waitFor(() => expect(api.createTool).toHaveBeenCalledWith(expect.objectContaining({
            name: "my-tool", scriptTemplate: expect.stringContaining("#!/bin/bash"),
        })));
    });

    it("shows the server's error message when creation fails", async () => {
        const { default: userEvent } = await import("@testing-library/user-event");
        vi.mocked(api.createTool).mockRejectedValueOnce(new Error("Tool definition has validation errors."));
        renderWithRouter(<ToolsPage />, "/");
        await userEvent.click(await screen.findByRole("button", { name: /Create Tool/ }));
        await userEvent.type(within(screen.getByRole("dialog")).getByRole("textbox", { name: /Name/ }), "bad");
        await userEvent.click(screen.getByRole("button", { name: "Create" }));
        expect(await screen.findByText("Tool definition has validation errors.")).toBeInTheDocument();
    });
});
