package io.apitomy.axiom.core.entities;

import io.quarkus.hibernate.orm.panache.PanacheEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * Tracks which agent is currently executing which work item.
 * Used by the AgentPool for cross-workload busy-state tracking. The unique
 * constraint on {@code agent_id} guarantees at most one lease per agent.
 */
@Entity
@Table(name = "agent_lease",
        uniqueConstraints = @UniqueConstraint(name = "uk_agent_lease_agent_id", columnNames = "agent_id"))
public class AgentLeaseEntity extends PanacheEntity {

    @Column(name = "agent_id", nullable = false)
    public Long agentId;

    @Column(name = "work_type", nullable = false)
    public String workType;

    @Column(name = "work_id", nullable = false)
    public Long workId;

    @Column(name = "leased_at", nullable = false)
    public Instant leasedAt;
}
