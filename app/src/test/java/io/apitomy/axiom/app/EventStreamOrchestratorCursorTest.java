package io.apitomy.axiom.app;

import io.apitomy.axiom.core.entities.EventProcessingLedgerEntity;
import io.apitomy.axiom.core.entities.EventSubscriptionEntity;
import io.apitomy.axiom.core.entities.StreamEventEntity;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests of the per-subscription scan cursor of {@link EventStreamOrchestrator}: once a
 * subscription has caught up, a tick only looks at events ingested since its last scan (minus
 * a grace period), and a full scan runs on the first tick, after the subscription changes and
 * periodically.
 */
@QuarkusTest
class EventStreamOrchestratorCursorTest {

    @Inject
    EventStreamOrchestrator orchestrator;

    @AfterEach
    @Transactional
    void cleanup() {
        EventProcessingLedgerEntity.deleteAll();
        StreamEventEntity.deleteAll();
        EventSubscriptionEntity.deleteAll();
    }

    // ── Helpers ─────────────────────────────────────────────────────

    private EventStreamOrchestrator target() {
        return (EventStreamOrchestrator) ClientProxy.unwrap(orchestrator);
    }

    private UUID insertEvent(Instant createdOn) {
        UUID id = UUID.randomUUID();
        QuarkusTransaction.requiringNew().run(() -> {
            StreamEventEntity event = new StreamEventEntity();
            event.id = id;
            event.sourceEventId = "cursor-" + id;
            event.source = "github";
            event.eventSourceId = "cursor-source";
            event.type = "issue.created";
            event.ref = "https://github.com/org/repo/issues/1";
            event.timestamp = Instant.now();
            event.actor = "{\"login\":\"tester\"}";
            event.payload = "{}";
            event.createdOn = createdOn;
            event.persist();
        });
        return id;
    }

    private Long insertSubscription(String name) {
        return QuarkusTransaction.requiringNew().call(() -> {
            EventSubscriptionEntity sub = new EventSubscriptionEntity();
            sub.name = name;
            sub.enabled = true;
            sub.filters = "event.type == 'none'";
            sub.createdOn = Instant.now();
            sub.modifiedOn = Instant.now();
            sub.persist();
            return sub.id;
        });
    }

    private boolean hasLedgerEntry(UUID eventId, Long subId) {
        return QuarkusTransaction.requiringNew().call(() -> EventProcessingLedgerEntity.count(
                "eventId = ?1 and subscriptionId = ?2", eventId, subId) > 0);
    }

    /** An ingest time well outside the grace period (a commit that lagged a whole day). */
    private static Instant longAgo() {
        return Instant.now().minus(Duration.ofDays(1));
    }

    // ── Tests ───────────────────────────────────────────────────────

    @Test
    void caughtUpSubscriptionOnlyScansRecentlyIngestedEvents() {
        Long subId = insertSubscription("cursor-recent");
        orchestrator.processNewEvents(); // first tick: full scan, cursor set

        UUID stale = insertEvent(longAgo());
        UUID fresh = insertEvent(Instant.now());
        orchestrator.processNewEvents();

        assertEquals(true, hasLedgerEntry(fresh, subId), "A newly ingested event is processed");
        assertEquals(false, hasLedgerEntry(stale, subId),
                "An event ingested before the cursor window is not scanned by an incremental tick");
    }

    @Test
    void eventCommittedLateWithinGracePeriodIsProcessed() {
        Long subId = insertSubscription("cursor-grace");
        orchestrator.processNewEvents();

        // created_on is set before commit: a slow commit lands behind the cursor
        UUID late = insertEvent(Instant.now().minus(Duration.ofMinutes(1)));
        orchestrator.processNewEvents();

        assertEquals(true, hasLedgerEntry(late, subId));
    }

    @Test
    void periodicFullScanPicksUpEventsOutsideTheWindow() {
        Long subId = insertSubscription("cursor-full-scan");
        orchestrator.processNewEvents();
        UUID stale = insertEvent(longAgo());
        orchestrator.processNewEvents();
        assertEquals(false, hasLedgerEntry(stale, subId));

        target().lastFullScanAt = Instant.now().minus(Duration.ofDays(1));
        orchestrator.processNewEvents();

        assertEquals(true, hasLedgerEntry(stale, subId), "The full scan is the safety net");
    }

    @Test
    void modifiedSubscriptionIsScannedFully() {
        Long subId = insertSubscription("cursor-modified");
        orchestrator.processNewEvents();
        UUID stale = insertEvent(longAgo());

        QuarkusTransaction.requiringNew().run(() -> {
            EventSubscriptionEntity sub = EventSubscriptionEntity.findById(subId);
            sub.modifiedOn = Instant.now().plusSeconds(1);
        });
        orchestrator.processNewEvents();

        assertEquals(true, hasLedgerEntry(stale, subId));
    }

    @Test
    void reEnabledSubscriptionIsScannedFully() {
        Long subId = insertSubscription("cursor-reenabled");
        orchestrator.processNewEvents();

        QuarkusTransaction.requiringNew().run(() ->
                EventSubscriptionEntity.update("enabled = false where id = ?1", subId));
        orchestrator.processNewEvents();
        UUID stale = insertEvent(longAgo());
        QuarkusTransaction.requiringNew().run(() ->
                EventSubscriptionEntity.update("enabled = true where id = ?1", subId));
        orchestrator.processNewEvents();

        assertEquals(true, hasLedgerEntry(stale, subId));
    }

    @Test
    void backlogLargerThanOneBatchIsDrainedByOneCall() {
        int count = 120;
        Long subId = insertSubscription("cursor-backlog");
        QuarkusTransaction.requiringNew().run(() -> {
            for (int i = 0; i < count; i++) {
                StreamEventEntity event = new StreamEventEntity();
                event.id = UUID.randomUUID();
                event.sourceEventId = "backlog-" + event.id;
                event.source = "github";
                event.eventSourceId = "cursor-source";
                event.type = "issue.created";
                event.ref = "https://github.com/org/repo/issues/1";
                event.timestamp = Instant.now();
                event.actor = "{}";
                event.payload = "{}";
                event.createdOn = Instant.now();
                event.persist();
            }
        });

        orchestrator.processNewEvents();

        long ledgered = QuarkusTransaction.requiringNew().call(() ->
                EventProcessingLedgerEntity.count("subscriptionId", subId));
        assertEquals(count, ledgered, "A full batch makes the orchestrator run again at once");
    }
}
