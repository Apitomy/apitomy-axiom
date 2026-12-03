package io.apitomy.axiom.core.tracing;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.jboss.logging.Logger;

import io.apitomy.axiom.core.entities.TraceEntity;
import io.apitomy.axiom.core.entities.TraceNodeEntity;
import io.apitomy.axiom.core.events.SseEvent;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;

/**
 * Central service for creating and managing execution traces. All write
 * operations use {@code QuarkusTransaction.requiringNew()} so trace data
 * is persisted even if the caller's transaction rolls back.
 */
@ApplicationScoped
public class TraceService {

    private static final Logger LOG = Logger.getLogger(TraceService.class);

    @Inject
    Event<SseEvent> sseEvents;

    /**
     * Creates a new trace and its root node.
     *
     * @param traceType       trace category (e.g. "event-pipeline")
     * @param summary         human-readable trace summary
     * @param eventId         associated stream event ID (nullable)
     * @param subjectId       associated subject ID (nullable)
     * @param rootNodeType       node type for the root node
     * @param rootNodeSummary    summary for the root node
     * @param rootEntityType     entity type for the root node (nullable)
     * @param rootEntityId       entity ID for the root node (nullable)
     * @return a {@link TraceContext} with the root node on the stack
     */
    public TraceContext createTrace(String traceType, String summary,
            UUID eventId, Long subjectId,
            String rootNodeType, String rootNodeSummary,
            String rootEntityType, Long rootEntityId) {
        TraceContext ctx = QuarkusTransaction.requiringNew().call(() -> {
            Instant now = Instant.now();

            TraceEntity trace = new TraceEntity();
            trace.traceId = UUID.randomUUID();
            trace.traceType = traceType;
            trace.status = "in-progress";
            trace.summary = truncate(summary, 1024);
            trace.eventId = eventId;
            trace.subjectId = subjectId;
            trace.startedOn = now;
            trace.persist();

            TraceNodeEntity rootNode = new TraceNodeEntity();
            rootNode.traceId = trace.traceId;
            rootNode.parentNodeId = null;
            rootNode.nodeType = rootNodeType;
            // The root node spans the whole trace: it stays in progress until completeTrace() closes it.
            rootNode.status = "in-progress";
            rootNode.summary = truncate(rootNodeSummary, 1024);
            rootNode.startedOn = now;
            rootNode.entityType = rootEntityType;
            rootNode.entityId = toEntityRef(rootEntityId);
            rootNode.persist();

            LOG.debugf("Created trace %s (%s) with root node %d",
                    trace.traceId, traceType, rootNode.id);
            return new TraceContext(trace.traceId, rootNode.id);
        });
        sseEvents.fire(SseEvent.traceUpdated(ctx.traceId()));
        return ctx;
    }

    /**
     * Adds a child node to an existing trace. The parent is determined by
     * {@code ctx.currentParentNodeId()} (top of the context stack).
     *
     * @param ctx        current trace context
     * @param nodeType   node type identifier
     * @param status     initial status (e.g. "in-progress", "completed")
     * @param summary    human-readable node summary
     * @param entityType type of the referenced detail entity (nullable)
     * @param entityId   ID of the referenced detail entity (nullable)
     * @return the new node's ID
     */
    public Long addNode(TraceContext ctx, String nodeType, String status,
            String summary, String entityType, Long entityId) {
        return addNodeInternal(ctx, nodeType, status, summary, entityType,
                toEntityRef(entityId));
    }

    /**
     * Adds a child node that references a UUID-keyed entity (e.g. a stream
     * event, entity type {@code "event"}). The parent is determined by
     * {@code ctx.currentParentNodeId()} (top of the context stack).
     *
     * @param ctx        current trace context
     * @param nodeType   node type identifier
     * @param status     initial status (e.g. "in-progress", "completed")
     * @param summary    human-readable node summary
     * @param entityType type of the referenced detail entity (nullable)
     * @param entityId   UUID of the referenced detail entity (nullable)
     * @return the new node's ID
     */
    public Long addUuidEntityNode(TraceContext ctx, String nodeType, String status,
            String summary, String entityType, UUID entityId) {
        return addNodeInternal(ctx, nodeType, status, summary, entityType,
                toEntityRef(entityId));
    }

    private Long addNodeInternal(TraceContext ctx, String nodeType, String status,
            String summary, String entityType, String entityId) {
        Long nodeId = QuarkusTransaction.requiringNew().call(() -> {
            TraceNodeEntity node = new TraceNodeEntity();
            node.traceId = ctx.traceId();
            node.parentNodeId = ctx.currentParentNodeId();
            node.nodeType = nodeType;
            node.status = status;
            node.summary = truncate(summary, 1024);
            node.startedOn = Instant.now();
            node.entityType = entityType;
            node.entityId = entityId;
            node.persist();

            LOG.debugf("Added trace node %d (%s) to trace %s under parent %d",
                    node.id, nodeType, ctx.traceId(), node.parentNodeId);
            return node.id;
        });
        sseEvents.fire(SseEvent.traceUpdated(ctx.traceId()));
        return nodeId;
    }

    /**
     * Completes a trace node by setting its completion timestamp, duration,
     * and final status.
     *
     * @param nodeId the node to complete
     * @param status final status (e.g. "completed", "failed")
     */
    public void completeNode(Long nodeId, String status) {
        UUID traceId = QuarkusTransaction.requiringNew().call(() -> {
            TraceNodeEntity node = TraceNodeEntity.findById(nodeId);
            if (node == null) {
                LOG.warnf("Trace node %d not found for completion", nodeId);
                return null;
            }
            Instant now = Instant.now();
            node.completedOn = now;
            node.durationMs = Duration.between(node.startedOn, now).toMillis();
            node.status = status;
            return node.traceId;
        });
        if (traceId != null) {
            sseEvents.fire(SseEvent.traceUpdated(traceId));
        }
    }

    /**
     * Completes a trace node and sets its entity reference. Use this overload
     * when the referenced entity is not known at node creation time.
     *
     * @param nodeId     the node to complete
     * @param status     final status
     * @param entityType type of the referenced detail entity
     * @param entityId   ID of the referenced detail entity
     */
    public void completeNode(Long nodeId, String status,
            String entityType, Long entityId) {
        UUID traceId = QuarkusTransaction.requiringNew().call(() -> {
            TraceNodeEntity node = TraceNodeEntity.findById(nodeId);
            if (node == null) {
                LOG.warnf("Trace node %d not found for completion", nodeId);
                return null;
            }
            Instant now = Instant.now();
            node.completedOn = now;
            node.durationMs = Duration.between(node.startedOn, now).toMillis();
            node.status = status;
            node.entityType = entityType;
            node.entityId = toEntityRef(entityId);
            return node.traceId;
        });
        if (traceId != null) {
            sseEvents.fire(SseEvent.traceUpdated(traceId));
        }
    }

    /**
     * Completes a trace node as {@code failed} and prefixes its summary with the error
     * message, so the failure reason is visible on the node itself.
     *
     * @param nodeId       the node to fail
     * @param errorMessage the failure reason (nullable)
     */
    public void failNode(Long nodeId, String errorMessage) {
        failNode(nodeId, errorMessage, null, null);
    }

    /**
     * Completes a trace node as {@code failed}, prefixes its summary with the error
     * message and, if given, sets its entity reference, all in one update.
     *
     * @param nodeId       the node to fail
     * @param errorMessage the failure reason (nullable)
     * @param entityType   type of the referenced detail entity (nullable; kept if null)
     * @param entityId     ID of the referenced detail entity (nullable)
     */
    public void failNode(Long nodeId, String errorMessage, String entityType, Long entityId) {
        UUID traceId = QuarkusTransaction.requiringNew().call(() -> {
            TraceNodeEntity node = TraceNodeEntity.findById(nodeId);
            if (node == null) {
                LOG.warnf("Trace node %d not found for failure", nodeId);
                return null;
            }
            Instant now = Instant.now();
            node.completedOn = now;
            node.durationMs = Duration.between(node.startedOn, now).toMillis();
            node.status = "failed";
            if (entityType != null) {
                node.entityType = entityType;
                node.entityId = toEntityRef(entityId);
            }
            if (errorMessage != null && !errorMessage.isBlank()) {
                // Error first so it survives truncation of long summaries
                node.summary = truncate("Failed: " + errorMessage + " — " + node.summary, 1024);
            }
            return node.traceId;
        });
        if (traceId != null) {
            sseEvents.fire(SseEvent.traceUpdated(traceId));
        }
    }

    /**
     * Completes the trace itself by setting its completion timestamp and
     * final status. A root node that is still in progress is closed with the
     * same status and its duration.
     *
     * @param traceId the trace to complete
     * @param status  final status (e.g. "completed", "failed")
     */
    public void completeTrace(UUID traceId, String status) {
        QuarkusTransaction.requiringNew().run(() -> {
            TraceEntity trace = TraceEntity.findById(traceId);
            if (trace == null) {
                LOG.warnf("Trace %s not found for completion", traceId);
                return;
            }
            Instant now = Instant.now();
            trace.completedOn = now;
            trace.status = status;
            List<TraceNodeEntity> openRoots = TraceNodeEntity.list(
                    "traceId = ?1 and parentNodeId is null and status = ?2", traceId, "in-progress");
            for (TraceNodeEntity root : openRoots) {
                root.status = status;
                root.completedOn = now;
                if (root.startedOn != null) {
                    root.durationMs = Duration.between(root.startedOn, now).toMillis();
                }
            }
            LOG.debugf("Completed trace %s with status %s", traceId, status);
        });
        sseEvents.fire(SseEvent.traceUpdated(traceId));
    }

    /**
     * Associates a trace with a subject after it was created (for example when the
     * subject only becomes known while the trace is running).
     *
     * @param traceId   the trace to update
     * @param subjectId the subject ID to set
     */
    public void setSubjectId(UUID traceId, Long subjectId) {
        QuarkusTransaction.requiringNew().run(() -> {
            TraceEntity trace = TraceEntity.findById(traceId);
            if (trace == null) {
                LOG.warnf("Trace %s not found for subject association", traceId);
                return;
            }
            trace.subjectId = subjectId;
        });
        sseEvents.fire(SseEvent.traceUpdated(traceId));
    }

    private static String toEntityRef(Object entityId) {
        return entityId == null ? null : entityId.toString();
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength - 3) + "...";
    }
}
