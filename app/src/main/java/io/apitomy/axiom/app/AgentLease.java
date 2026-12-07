package io.apitomy.axiom.app;

import io.apitomy.axiom.agents.spi.Agent;

/**
 * Value record representing an active lease of an agent from the pool.
 * The lease ties a configured agent entity (a pool slot) to its runtime
 * Agent implementation for the duration of a single work item execution.
 *
 * @param agentEntityId   the database ID of the AgentEntity slot
 * @param agentEntityName the human-readable name of the agent slot
 * @param agent           the resolved Agent implementation
 * @param leaseId         the ID of the {@code agent_lease} row backing this lease, or null when not persisted
 */
public record AgentLease(Long agentEntityId, String agentEntityName, Agent agent, Long leaseId) {

    /**
     * Creates a lease without a backing lease row (used by tests and mocks).
     *
     * @param agentEntityId   the database ID of the AgentEntity slot
     * @param agentEntityName the human-readable name of the agent slot
     * @param agent           the resolved Agent implementation
     */
    public AgentLease(Long agentEntityId, String agentEntityName, Agent agent) {
        this(agentEntityId, agentEntityName, agent, null);
    }
}
