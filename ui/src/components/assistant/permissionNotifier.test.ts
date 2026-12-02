import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createPermissionNotifier } from "./permissionNotifier";

class FakeNotification {
    static permission: NotificationPermission = "granted";
    static instances: FakeNotification[] = [];
    title: string;
    options: NotificationOptions | undefined;
    closed: boolean = false;
    onclick: (() => void) | null = null;
    onclose: (() => void) | null = null;

    constructor(title: string, options?: NotificationOptions) {
        this.title = title;
        this.options = options;
        FakeNotification.instances.push(this);
    }

    close(): void {
        this.closed = true;
        this.onclose?.();
    }
}

describe("permissionNotifier", () => {
    let hidden: boolean;
    let focused: boolean;

    beforeEach(() => {
        FakeNotification.instances = [];
        FakeNotification.permission = "granted";
        hidden = true;
        focused = false;
        vi.stubGlobal("Notification", FakeNotification);
        vi.spyOn(document, "hidden", "get").mockImplementation(() => hidden);
        vi.spyOn(document, "hasFocus").mockImplementation(() => focused);
    });

    afterEach(() => {
        vi.unstubAllGlobals();
        vi.restoreAllMocks();
    });

    it("notifies for a pending request when the page is hidden", () => {
        const notifier = createPermissionNotifier();
        notifier.request("r1", "Bash");
        notifier.flush();

        expect(FakeNotification.instances).toHaveLength(1);
        expect(FakeNotification.instances[0].title).toBe("Action required");
        expect(FakeNotification.instances[0].options?.tag).toBe("axiom-permission-r1");
    });

    it("notifies when the tab is visible but the window is not focused", () => {
        hidden = false;
        const notifier = createPermissionNotifier();
        notifier.request("r1", "Bash");
        notifier.flush();

        expect(FakeNotification.instances).toHaveLength(1);
    });

    it("does not notify when the page is visible and focused", () => {
        hidden = false;
        focused = true;
        const notifier = createPermissionNotifier();
        notifier.request("r1", "Bash");
        notifier.flush();

        expect(FakeNotification.instances).toHaveLength(0);
    });

    it("does not notify for requests already resolved within the same batch (history replay)", () => {
        const notifier = createPermissionNotifier();
        notifier.request("r1", "Bash");
        notifier.resolve("r1");
        notifier.flush();

        expect(FakeNotification.instances).toHaveLength(0);
    });

    it("notifies at most once per request, even when replayed", () => {
        const notifier = createPermissionNotifier();
        notifier.request("r1", "Bash");
        notifier.flush();
        notifier.request("r1", "Bash");
        notifier.flush();

        expect(FakeNotification.instances).toHaveLength(1);
    });

    it("closes the notification when the request is resolved", () => {
        const notifier = createPermissionNotifier();
        notifier.request("r1", "Bash");
        notifier.flush();
        notifier.resolve("r1");

        expect(FakeNotification.instances[0].closed).toBe(true);
    });

    it("does not notify without notification permission", () => {
        FakeNotification.permission = "denied";
        const notifier = createPermissionNotifier();
        notifier.request("r1", "Bash");
        notifier.flush();

        expect(FakeNotification.instances).toHaveLength(0);
    });

    it("reset drops queued requests and closes showing notifications", () => {
        const notifier = createPermissionNotifier();
        notifier.request("r1", "Bash");
        notifier.flush();
        notifier.request("r2", "Edit");
        notifier.reset();
        notifier.flush();

        expect(FakeNotification.instances).toHaveLength(1);
        expect(FakeNotification.instances[0].closed).toBe(true);
    });
});
