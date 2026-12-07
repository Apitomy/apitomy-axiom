-- Axiom 3.x incremental migration 14.
--
-- At most one lease per agent, enforced by the database so concurrent tryLease calls cannot both lease the
-- same agent. Duplicate leases (possible before this constraint) are removed first, keeping the oldest row.
delete from agent_lease l
    where exists (select 1 from agent_lease o where o.agent_id = l.agent_id and o.id < l.id);

alter table agent_lease add constraint uk_agent_lease_agent_id unique (agent_id);
