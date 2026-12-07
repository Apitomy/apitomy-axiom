package io.apitomy.axiom.app;

import io.apitomy.axiom.agents.spi.Agent;
import io.apitomy.axiom.agents.spi.AgentRegistry;
import io.apitomy.axiom.core.entities.AgentCapabilityEntity;
import io.apitomy.axiom.core.entities.AgentEntity;
import io.apitomy.axiom.core.entities.AgentLeaseEntity;
import io.apitomy.axiom.core.util.GlobMatcher;
import jakarta.enterprise.context.ApplicationScoped;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.hibernate.exception.ConstraintViolationException;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Concurrency governance service for the agent pool. Manages lease-based
 * assignment of configured agent slots to work items (tasks).
 * Each agent slot can only execute one work item at a time.
 *
 * <p>Resolution order when selecting an agent for a work item:</p>
 * <ol>
 *   <li>Explicit assignment: if an agent entity ID is provided, use that agent</li>
 *   <li>Capability match: find an idle agent whose capabilities match the
 *       requested capability via glob patterns (e.g. "openapi:*")</li>
 * </ol>
 *
 * <p>No fallback tier — if no matching agent is available, the lease request fails.</p>
 */
@ApplicationScoped
public class AgentPool {

    private static final Logger LOG = Logger.getLogger(AgentPool.class);

    @Inject
    AgentRegistry agentRegistry;

    /**
     * Deletes all lease rows left by a previous process (e.g. after a crash or restart). Called once at
     * startup by {@link TaskExecutionService#onStartup}, before interrupted tasks are failed, so that the
     * agents are free again when the next task is dispatched.
     */
    @Transactional
    public void releaseOrphanedLeases() {
        long orphaned = AgentLeaseEntity.deleteAll();
        if (orphaned > 0) {
            LOG.infof("Cleaned up %d orphaned agent lease(s) from previous run", orphaned);
        }
    }

    /**
     * Attempts to lease an agent for executing a work item.
     *
     * @param capability    the capability to match (e.g. action type name), or null
     * @param engine        the agent type the work item requires (e.g. {@code opencode}), or null/blank for any
     * @param agentEntityId explicit agent entity ID assignment, or null for auto-resolve; ignored when that agent
     *                      is not of the required engine
     * @param workloadType  the type of workload (e.g. "task")
     * @param workloadId    the ID of the workload being executed
     * @return an AgentLease if a matching agent is free, or empty if none is available
     */
    @Transactional
    public Optional<AgentLease> tryLease(String capability, String engine, Long agentEntityId,
                                         String workloadType, Long workloadId) {
        // Tier 1: explicit agent assignment (only if it runs the required engine)
        if (agentEntityId != null) {
            AgentEntity agent = AgentEntity.findById(agentEntityId);
            if (agent != null && agent.enabled && matchesEngine(agent, engine)) {
                return isLeased(agent.id) ? Optional.empty() : createLease(agent, workloadType, workloadId);
            }
        }

        // Tier 2: capability match via glob patterns, restricted to the required engine
        List<AgentEntity> agents = AgentEntity.list("enabled = true ORDER BY id ASC");
        for (AgentEntity agent : agents) {
            if (!matchesEngine(agent, engine) || isLeased(agent.id)) {
                continue;
            }
            List<String> capabilities = AgentCapabilityEntity.findCapabilities(agent.id);
            if (capability == null || GlobMatcher.anyMatches(capabilities, capability)) {
                Optional<AgentLease> lease = createLease(agent, workloadType, workloadId);
                if (lease.isPresent()) {
                    return lease;
                }
            }
        }

        // No fallback — strict matching
        if (capability != null) {
            LOG.warnf("No %sagent with capability matching '%s' is available",
                    isBlank(engine) ? "" : engine + " ", capability);
        }
        return Optional.empty();
    }

    /**
     * Whether at least one enabled agent of the given engine exists (busy or not), regardless of its
     * capabilities.
     *
     * @param engine the agent type, or null/blank for any
     * @return true if such an agent is configured
     */
    public boolean hasEnabledAgent(String engine) {
        return hasEligibleAgent(null, engine, null);
    }

    /**
     * Whether at least one enabled agent could ever serve the work item, busy or not. Uses the same
     * matching rules as {@link #tryLease}: the explicitly assigned agent (if enabled and of the required
     * engine), otherwise any enabled agent of the required engine whose capabilities glob-match.
     *
     * @param capability    the capability to match, or null for any
     * @param engine        the agent type, or null/blank for any
     * @param agentEntityId explicit agent entity ID assignment, or null
     * @return true if a matching agent is configured, so the work item should wait rather than fail
     */
    public boolean hasEligibleAgent(String capability, String engine, Long agentEntityId) {
        if (agentEntityId != null) {
            AgentEntity assigned = AgentEntity.findById(agentEntityId);
            if (assigned != null && assigned.enabled && matchesEngine(assigned, engine)) {
                return true;
            }
        }
        List<AgentEntity> agents = AgentEntity.list("enabled = true");
        return agents.stream()
                .filter(agent -> matchesEngine(agent, engine))
                .anyMatch(agent -> capability == null
                        || GlobMatcher.anyMatches(AgentCapabilityEntity.findCapabilities(agent.id), capability));
    }

    private static boolean matchesEngine(AgentEntity agent, String engine) {
        return isBlank(engine) || engine.equals(agent.agentType);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Releases a previously acquired lease, making the agent slot available
     * for new work items. Only the lease's own row is deleted, so releasing a
     * stale lease never frees an agent that has since been leased again.
     *
     * @param lease the lease to release
     */
    @Transactional
    public void release(AgentLease lease) {
        if (lease == null) {
            return;
        }
        long deleted = lease.leaseId() != null
                ? AgentLeaseEntity.delete("id", lease.leaseId())
                : AgentLeaseEntity.delete("agentId", lease.agentEntityId());
        if (deleted > 0) {
            LOG.infof("Released agent '%s' (ID: %d)",
                    lease.agentEntityName(), lease.agentEntityId());
        }
    }

    /**
     * Checks whether an agent entity is currently leased (has an active lease).
     *
     * @param agentEntityId the agent entity ID to check
     * @return true if the agent has an active lease
     */
    public boolean isLeased(Long agentEntityId) {
        return AgentLeaseEntity.count("agentId", agentEntityId) > 0;
    }

    /**
     * Creates a lease for an agent to execute a workload. The lease row is inserted and committed in its own
     * transaction; the unique constraint on {@code agent_lease.agent_id} makes the insert fail when another
     * caller leased the agent concurrently, in which case the agent is treated as busy.
     *
     * @param agentEntity  the agent entity to lease
     * @param workloadType the type of workload (e.g. "task")
     * @param workloadId   the ID of the workload being executed
     * @return the created AgentLease, or empty if the agent was leased concurrently
     */
    private Optional<AgentLease> createLease(AgentEntity agentEntity, String workloadType, Long workloadId) {
        String resolvedType = agentEntity.agentType;
        Agent agent = agentRegistry.getAgent(resolvedType);
        Long agentId = agentEntity.id;

        Long leaseId;
        try {
            leaseId = QuarkusTransaction.requiringNew().call(() -> {
                AgentLeaseEntity lease = new AgentLeaseEntity();
                lease.agentId = agentId;
                lease.workType = workloadType != null ? workloadType : "general";
                lease.workId = workloadId != null ? workloadId : 0L;
                lease.leasedAt = Instant.now();
                lease.persistAndFlush();
                return lease.id;
            });
        } catch (RuntimeException e) {
            if (isConstraintViolation(e)) {
                LOG.debugf("Agent '%s' (ID: %d) was leased concurrently", agentEntity.name, agentId);
                return Optional.empty();
            }
            throw e;
        }

        LOG.infof("Leased agent '%s' (ID: %d, type: %s) for workload '%s:%d'",
                agentEntity.name, agentId, resolvedType, workloadType, workloadId);
        return Optional.of(new AgentLease(agentId, agentEntity.name, agent, leaseId));
    }

    private static boolean isConstraintViolation(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException) {
                return true;
            }
        }
        return false;
    }

}
