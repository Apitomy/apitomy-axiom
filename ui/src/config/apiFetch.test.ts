import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { apiFetch, AXIOM_CLIENT_HEADER } from "./apiFetch";

describe("apiFetch", () => {
    const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => new Response(null, { status: 204 }));

    beforeEach(() => {
        fetchMock.mockClear();
        vi.stubGlobal("fetch", fetchMock);
    });

    afterEach(() => {
        vi.unstubAllGlobals();
    });

    function sentHeaders(): Headers {
        const init = fetchMock.mock.calls[0][1] as RequestInit;
        return new Headers(init.headers);
    }

    it("passes GET requests through unchanged", async () => {
        await apiFetch("/api/v1/x");
        expect(fetchMock).toHaveBeenCalledWith("/api/v1/x");
    });

    it.each(["POST", "PUT", "PATCH", "DELETE", "post"])("adds the client header to %s", async (method) => {
        await apiFetch("/api/v1/x", { method });
        expect(sentHeaders().get(AXIOM_CLIENT_HEADER)).toBe("axiom-ui");
    });

    it("keeps existing headers", async () => {
        await apiFetch("/api/v1/x", { method: "POST", headers: { "Content-Type": "application/json" } });
        const headers = sentHeaders();
        expect(headers.get("Content-Type")).toBe("application/json");
        expect(headers.get(AXIOM_CLIENT_HEADER)).toBe("axiom-ui");
    });

    it("does not set a Content-Type for FormData bodies", async () => {
        const body = new FormData();
        body.append("file", new Blob(["x"]), "x.txt");
        await apiFetch("/api/v1/x", { method: "POST", body });
        const init = fetchMock.mock.calls[0][1] as RequestInit;
        expect(init.body).toBe(body);
        expect(sentHeaders().has("Content-Type")).toBe(false);
    });
});
