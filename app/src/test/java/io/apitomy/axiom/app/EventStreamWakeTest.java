package io.apitomy.axiom.app;

import io.apitomy.axiom.core.entities.EventProcessingLedgerEntity;
import io.apitomy.axiom.core.entities.EventSubscriptionEntity;
import io.apitomy.axiom.core.entities.RoutingOutcomeEntity;
import io.apitomy.axiom.core.entities.RoutingOutcomeItemEntity;
import io.apitomy.axiom.core.entities.StreamEventEntity;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that the {@link EventStreamOrchestrator} processes work as soon as it is committed
 * (a new stream event, a manual retry) rather than on its next scheduled tick. The scheduled
 * tick is off in tests, so only a wake-up can process anything here.
 */
@QuarkusTest
@TestProfile(EventStreamWakeTest.WakeEnabled.class)
class EventStreamWakeTest {

    /**
     * Enables the wake-up (off in the default test profile, where tests drive ticks directly).
     */
    public static class WakeEnabled implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("axiom.stream-pipeline.wake-on-ingest", "true");
        }
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Inject
    EventStreamOrchestrator orchestrator;

    @Inject
    SystemEventPublisher systemEventPublisher;

    @AfterEach
    void cleanup() throws Exception {
        // Let the woken run finish before deleting what it may still be processing
        Object target = ClientProxy.unwrap(orchestrator);
        Field running = EventStreamOrchestrator.class.getDeclaredField("running");
        running.setAccessible(true);
        await("The orchestrator is idle", () -> {
            try {
                return !((AtomicBoolean) running.get(target)).get();
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        });
        QuarkusTransaction.requiringNew().run(() -> {
            RoutingOutcomeItemEntity.deleteAll();
            RoutingOutcomeEntity.deleteAll();
            EventProcessingLedgerEntity.deleteAll();
            StreamEventEntity.deleteAll();
            EventSubscriptionEntity.deleteAll();
        });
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

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), what + " within " + TIMEOUT);
    }

    private String ledgerStatus(UUID eventId, Long subId) {
        return QuarkusTransaction.requiringNew().call(() -> {
            EventProcessingLedgerEntity entry = EventProcessingLedgerEntity.find(
                    "eventId = ?1 and subscriptionId = ?2", eventId, subId).firstResult();
            return entry != null ? entry.status : null;
        });
    }

    @Test
    void persistedStreamEventIsProcessedWithoutWaitingForTheScheduledTick() throws Exception {
        Long subId = insertSubscription("wake-ingest");

        UUID eventId = QuarkusTransaction.requiringNew().call(() -> systemEventPublisher.publish(
                "sdk", "axiom", "custom.thing", "", "{}", "{}", Instant.now()));

        await("The new event is ledgered", () -> ledgerStatus(eventId, subId) != null);
    }

    @Test
    void newSubscriptionProcessesExistingEventsWithoutWaitingForTheScheduledTick() throws Exception {
        UUID eventId = UUID.randomUUID();
        QuarkusTransaction.requiringNew().run(() -> {
            StreamEventEntity event = new StreamEventEntity();
            event.id = eventId;
            event.sourceEventId = "wake-" + eventId;
            event.source = "github";
            event.eventSourceId = "wake-source";
            event.type = "issue.created";
            event.ref = "https://github.com/org/repo/issues/1";
            event.timestamp = Instant.now();
            event.actor = "{}";
            event.payload = "{}";
            event.createdOn = Instant.now();
            event.persist();
        });

        int subId = given().contentType(ContentType.JSON)
                .body("""
                    {"name": "wake-new-sub", "enabled": true, "filters": "event.type == 'none'",
                     "processEventsFrom": "2020-01-01T00:00:00Z"}
                    """)
                .when().post("/api/v1/subscriptions")
                .then().statusCode(200)
                .extract().path("id");

        await("The existing event is ledgered for the new subscription",
                () -> ledgerStatus(eventId, (long) subId) != null);
    }

    @Test
    void matchingEventIsRoutedOnTheWakeUpThread() throws Exception {
        Long subId = QuarkusTransaction.requiringNew().call(() -> {
            EventSubscriptionEntity sub = new EventSubscriptionEntity();
            sub.name = "wake-route";
            sub.enabled = true;
            sub.filters = "event.type == 'custom.routed'";
            sub.routing = "[{\"type\": \"workflow-dispatch\"}]";
            sub.createdOn = Instant.now();
            sub.modifiedOn = Instant.now();
            sub.persist();
            return sub.id;
        });

        UUID eventId = QuarkusTransaction.requiringNew().call(() -> systemEventPublisher.publish(
                "sdk", "axiom", "custom.routed", "", "{}", "{}", Instant.now()));

        await("The matching event is routed",
                () -> EventProcessingLedgerEntity.COMPLETED.equals(ledgerStatus(eventId, subId)));
    }

    @Test
    void manualRetryIsProcessedWithoutWaitingForTheScheduledTick() throws Exception {
        Long subId = insertSubscription("wake-retry");
        UUID eventId = UUID.randomUUID();
        Long ledgerId = QuarkusTransaction.requiringNew().call(() -> {
            StreamEventEntity event = new StreamEventEntity();
            event.id = eventId;
            event.sourceEventId = "wake-" + eventId;
            event.source = "github";
            event.eventSourceId = "wake-source";
            event.type = "issue.created";
            event.ref = "https://github.com/org/repo/issues/1";
            event.timestamp = Instant.now();
            event.actor = "{}";
            event.payload = "{}";
            event.createdOn = Instant.now();
            event.persist();
            // A failed entry whose automatic retry is far away
            EventProcessingLedgerEntity entry = new EventProcessingLedgerEntity();
            entry.eventId = eventId;
            entry.subscriptionId = subId;
            entry.status = EventProcessingLedgerEntity.FAILED;
            entry.attemptCount = 1;
            entry.nextAttemptAt = Instant.now().plus(Duration.ofDays(1));
            entry.createdOn = Instant.now();
            entry.persist();
            return entry.id;
        });

        orchestrator.retryNow(ledgerId);

        // The filter does not match, so the retry re-evaluates it and skips the entry
        await("The retried entry is processed",
                () -> EventProcessingLedgerEntity.SKIPPED.equals(ledgerStatus(eventId, subId)));
    }
}
