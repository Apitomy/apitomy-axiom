/** Header the backend requires on state-changing browser requests (CSRF protection). */
export const AXIOM_CLIENT_HEADER = "X-Axiom-Client";

const AXIOM_CLIENT_VALUE = "axiom-ui";

const SAFE_METHODS = new Set(["GET", "HEAD", "OPTIONS"]);

/**
 * Calls `fetch` for an Axiom API request.
 *
 * State-changing requests (POST, PUT, PATCH, DELETE) get the `X-Axiom-Client` header, without which
 * the backend rejects browser requests. Other headers and the body are kept as they are (a FormData
 * body keeps the browser-generated multipart Content-Type). GET requests are passed through unchanged.
 *
 * @param input the request URL
 * @param init the request options
 * @returns the fetch response
 */
export function apiFetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response> {
    const method = (init?.method ?? "GET").toUpperCase();
    if (init === undefined || SAFE_METHODS.has(method)) {
        return init === undefined ? fetch(input) : fetch(input, init);
    }
    return fetch(input, { ...init, headers: withClientHeader(init.headers) });
}

function withClientHeader(headers: HeadersInit | undefined): HeadersInit {
    if (headers instanceof Headers) {
        const copy = new Headers(headers);
        copy.set(AXIOM_CLIENT_HEADER, AXIOM_CLIENT_VALUE);
        return copy;
    }
    if (Array.isArray(headers)) {
        return [...headers, [AXIOM_CLIENT_HEADER, AXIOM_CLIENT_VALUE]];
    }
    return { ...(headers ?? {}), [AXIOM_CLIENT_HEADER]: AXIOM_CLIENT_VALUE };
}
