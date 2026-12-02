/**
 * Browser notifications for assistant permission requests that are blocking the session on the user.
 *
 * Requests are queued as they are seen and only turned into notifications on {@link PermissionNotifier.flush}.
 * This lets a caller replay a batch of events (e.g. session history after a reconnect) and only notify for
 * requests that are still unresolved at the end of the batch. Each request is notified at most once, and its
 * notification is closed as soon as the request is resolved.
 */
export interface PermissionNotifier {
    /** Records a permission request that is waiting on the user. */
    request(requestId: string, toolName: string): void;
    /** Records that a permission request was resolved, closing its notification if one is showing. */
    resolve(requestId: string): void;
    /** Shows notifications for queued, still-unresolved requests (if the user is not looking at the page). */
    flush(): void;
    /** Drops queued requests and closes any notifications that are showing. */
    reset(): void;
}

/** Returns true when the user is not currently looking at this page. */
function isPageUnattended(): boolean {
    return document.hidden || !document.hasFocus();
}

/** Builds the notification title and body for a permission request. */
function describe(toolName: string): { title: string; body: string } {
    if (toolName === "ExitPlanMode") {
        return { title: "Plan ready for review", body: "An assistant plan is waiting for your approval." };
    }
    if (toolName === "AskUserQuestion") {
        return { title: "Question from assistant", body: "The assistant is asking you a question." };
    }
    return { title: "Action required", body: `${toolName} needs your approval` };
}

/**
 * Creates a {@link PermissionNotifier}.
 *
 * @returns a new notifier with its own queue and notification bookkeeping
 */
export function createPermissionNotifier(): PermissionNotifier {
    const queued: Map<string, string> = new Map();
    const handled: Set<string> = new Set();
    const showing: Map<string, Notification> = new Map();

    const close = (requestId: string): void => {
        const notification: Notification | undefined = showing.get(requestId);
        if (notification) {
            showing.delete(requestId);
            notification.close();
        }
    };

    return {
        request(requestId: string, toolName: string): void {
            if (!handled.has(requestId)) {
                queued.set(requestId, toolName);
            }
        },

        resolve(requestId: string): void {
            queued.delete(requestId);
            handled.add(requestId);
            close(requestId);
        },

        flush(): void {
            if (queued.size === 0) {
                return;
            }
            const canNotify: boolean = "Notification" in window
                && Notification.permission === "granted"
                && isPageUnattended();
            for (const [requestId, toolName] of queued) {
                // Mark as handled even when not shown: the user is looking at the page, so there is
                // nothing to alert them about later for this request.
                handled.add(requestId);
                if (!canNotify) {
                    continue;
                }
                const { title, body } = describe(toolName);
                const notification: Notification = new Notification(title, {
                    body,
                    tag: `axiom-permission-${requestId}`,
                });
                notification.onclick = () => {
                    window.focus();
                    close(requestId);
                };
                notification.onclose = () => {
                    if (showing.get(requestId) === notification) {
                        showing.delete(requestId);
                    }
                };
                showing.set(requestId, notification);
            }
            queued.clear();
        },

        reset(): void {
            queued.clear();
            for (const requestId of [...showing.keys()]) {
                close(requestId);
            }
        },
    };
}
