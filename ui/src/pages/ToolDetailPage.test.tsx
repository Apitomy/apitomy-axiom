import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { ToolDetailPage } from "./ToolDetailPage";
import * as api from "../config/api";

vi.mock("../config/api", async (orig) => ({
    ...(await orig<typeof import("../config/api")>()),
    fetchTool: vi.fn(),
    updateTool: vi.fn(),
    validateTool: vi.fn().mockResolvedValue({ valid: true, messages: [] }),
    fetchSecrets: vi.fn().mockResolvedValue([]),
}));

function renderPage() {
    render(<MemoryRouter initialEntries={["/tools/3"]}><Routes>
        <Route path="/tools/:toolId" element={<ToolDetailPage />} />
    </Routes></MemoryRouter>);
}

describe("ToolDetailPage", () => {
    it("preserves the tool's environment when saving an unrelated change", async () => {
        vi.mocked(api.fetchTool).mockResolvedValue({
            id: 3, name: "t", description: "d", scriptTemplate: "echo hi", parameters: [], labels: [],
            environment: { GH_TOKEN: "${secret:GH_TOKEN}" },
        } as never);
        vi.mocked(api.updateTool).mockResolvedValueOnce({ id: 3, name: "t" } as never);
        renderPage();
        await userEvent.type(await screen.findByLabelText("Description"), "x");
        await userEvent.click(screen.getByRole("button", { name: /Save Changes/ }));
        expect(api.updateTool).toHaveBeenLastCalledWith(3, expect.objectContaining({
            description: "dx", environment: { GH_TOKEN: "${secret:GH_TOKEN}" },
        }));
    });
});
