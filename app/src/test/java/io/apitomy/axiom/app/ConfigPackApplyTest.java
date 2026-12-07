package io.apitomy.axiom.app;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.apitomy.axiom.api.beans.PackExportRequest;
import io.apitomy.axiom.app.validation.ConfigValidationException;
import io.apitomy.axiom.core.entities.ActionTypeEntity;
import io.apitomy.axiom.core.entities.EventSubscriptionEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionVersionEntity;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests validated, ordered, transactional application of configuration packs. */
@QuarkusTest
class ConfigPackApplyTest {

    private static final String PACK_TEMPLATE = """
        {
          "actionTypes": [
            {"name": "at-SFX", "executionMode": "script", "scriptTemplate": "echo hi"}
          ],
          "workflowDefinitions": [
            {"name": "wf-SFX", "content": {
              "id": "wf-SFX", "name": "wf-SFX",
              "nodes": [
                {"id": "s", "type": "start", "name": "Start", "config": {}, "position": {"x": 0, "y": 0}},
                {"id": "a", "type": "action", "name": "Do", "config": {"actionType": "at-SFX"},
                 "position": {"x": 200, "y": 0}},
                {"id": "e", "type": "end", "name": "End", "config": {}, "position": {"x": 400, "y": 0}}
              ],
              "edges": [
                {"id": "e1", "source": "s", "target": "a", "priority": 0, "isDefault": true},
                {"id": "e2", "source": "a", "target": "e", "priority": 0, "isDefault": true}
              ]}}
          ],
          "subscriptions": [
            {"name": "sub-SFX", "filterExpression": "event.type == 'issue.created'",
             "routing": [{"type": "create-workflow", "workflowDefinitionName": "wf-SFX"}]}
          ]
        }
        """;

    @Inject
    ImportExportService importExportService;

    @Inject
    ObjectMapper mapper;

    /** MCP server transport, headers, timeout and enabled flag survive export and import. */
    @Test
    void mcpServerFieldsRoundTripThroughPack() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        Long id = QuarkusTransaction.requiringNew().call(() -> {
            io.apitomy.axiom.core.entities.McpServerEntity e = new io.apitomy.axiom.core.entities.McpServerEntity();
            e.name = "rt-" + sfx;
            e.serverUrl = "https://x.io/sse";
            e.transport = "sse";
            e.headers = "{\"Authorization\":\"Bearer t\"}";
            e.timeoutMs = 4000;
            e.enabled = false;
            e.persist();
            return e.id;
        });
        PackExportRequest req = new PackExportRequest();
        req.setMcpServerIds(List.of(id));
        JsonNode pack = importExportService.exportPack(req);
        QuarkusTransaction.requiringNew().run(() ->
                io.apitomy.axiom.core.entities.McpServerEntity.deleteById(id));

        importExportService.importPack(pack);
        QuarkusTransaction.requiringNew().run(() -> {
            io.apitomy.axiom.core.entities.McpServerEntity e =
                    io.apitomy.axiom.core.entities.McpServerEntity.find("name", "rt-" + sfx).firstResult();
            assertNotNull(e);
            assertEquals("sse", e.transport);
            assertTrue(e.headers.contains("Bearer t"));
            assertEquals(4000, e.timeoutMs);
            assertFalse(e.enabled);
            e.delete();
        });
    }

    /** Action type MCP server selections survive export and import. */
    @Test
    void actionTypeMcpServersRoundTripThroughPack() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        Long id = QuarkusTransaction.requiringNew().call(() -> {
            ActionTypeEntity at = new ActionTypeEntity();
            at.name = "atm-" + sfx;
            at.executionMode = "agent";
            at.promptTemplate = "Do it";
            at.mcpServers.addAll(List.of("github", "jira"));
            at.persist();
            return at.id;
        });
        JsonNode item = QuarkusTransaction.requiringNew().call(() ->
                importExportService.serializeActionType(ActionTypeEntity.findById(id)));
        assertEquals("github", item.path("mcpServers").get(0).asString());
        QuarkusTransaction.requiringNew().run(() -> ActionTypeEntity.deleteById(id));

        ObjectNode pack = mapper.createObjectNode();
        pack.putArray("actionTypes").add(item);
        pack.putArray("mcpServers")
                .add(mapper.createObjectNode().put("name", "github").put("serverCommand", "npx"))
                .add(mapper.createObjectNode().put("name", "jira").put("serverCommand", "npx"));
        importExportService.importOrUpdatePack(pack);
        QuarkusTransaction.requiringNew().run(() -> {
            ActionTypeEntity at = ActionTypeEntity.find("name", "atm-" + sfx).firstResult();
            assertEquals(List.of("github", "jira"), at.mcpServers);
            at.delete();
            io.apitomy.axiom.core.entities.McpServerEntity.delete("name in ?1", List.of("github", "jira"));
        });
    }

    /** A pack with an action type, a workflow using it, and a subscription naming the workflow applies. */
    @Test
    void packWithCrossReferencesApplies() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        JsonNode pack = mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx));
        importExportService.importOrUpdatePack(pack);
        QuarkusTransaction.requiringNew().run(() -> {
            WorkflowDefinitionEntity def = WorkflowDefinitionEntity.find("name", "wf-" + sfx).firstResult();
            assertNotNull(def);
            assertEquals(1, def.currentVersion);
            EventSubscriptionEntity sub = EventSubscriptionEntity.find("name", "sub-" + sfx).firstResult();
            assertTrue(sub.routing.contains("\"workflowDefinitionId\":" + def.id), sub.routing);
            assertFalse(sub.enabled);
        });
    }

    /**
     * An exported subscription routes by workflow name, so importing it where the workflow has a different
     * ID routes to the imported workflow rather than to the source instance's ID.
     */
    @Test
    void exportedRoutingIsPortableByWorkflowName() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        importExportService.importOrUpdatePack(mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx)));
        PackExportRequest req = QuarkusTransaction.requiringNew().call(() -> {
            PackExportRequest r = new PackExportRequest();
            r.setWorkflowDefinitionIds(List.of(WorkflowDefinitionEntity
                    .<WorkflowDefinitionEntity>find("name", "wf-" + sfx).firstResult().id));
            r.setSubscriptionIds(List.of(EventSubscriptionEntity
                    .<EventSubscriptionEntity>find("name", "sub-" + sfx).firstResult().id));
            return r;
        });
        JsonNode exported = QuarkusTransaction.requiringNew().call(() -> importExportService.exportPack(req));
        JsonNode rule = exported.path("subscriptions").get(0).path("routing").get(0);
        assertEquals("wf-" + sfx, rule.path("workflowDefinitionName").asString(), rule.toString());
        assertFalse(rule.has("workflowDefinitionId"), rule.toString());

        // Simulate another instance: the same workflow under a new name, so it gets a different ID.
        String other = UUID.randomUUID().toString().substring(0, 8);
        JsonNode copy = mapper.readTree(exported.toString()
                .replace("wf-" + sfx, "wf-" + other).replace("sub-" + sfx, "sub-" + other));
        importExportService.importPack(copy);
        QuarkusTransaction.requiringNew().run(() -> {
            WorkflowDefinitionEntity def = WorkflowDefinitionEntity.find("name", "wf-" + other).firstResult();
            EventSubscriptionEntity sub = EventSubscriptionEntity.find("name", "sub-" + other).firstResult();
            assertTrue(sub.routing.contains("\"workflowDefinitionId\":" + def.id), sub.routing);
        });
    }

    /** An old pack whose routing has only a workflowDefinitionId still imports. */
    @Test
    void legacyRoutingByIdStillImports() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        importExportService.importOrUpdatePack(mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx)));
        Long defId = QuarkusTransaction.requiringNew().call(() -> WorkflowDefinitionEntity
                .<WorkflowDefinitionEntity>find("name", "wf-" + sfx).firstResult().id);
        String other = UUID.randomUUID().toString().substring(0, 8);
        ObjectNode pack = mapper.createObjectNode();
        ObjectNode sub = pack.putArray("subscriptions").addObject();
        sub.put("name", "sub-" + other);
        sub.putArray("routing").addObject().put("type", "create-workflow").put("workflowDefinitionId", defId);
        importExportService.importPack(pack);
        QuarkusTransaction.requiringNew().run(() -> {
            EventSubscriptionEntity s = EventSubscriptionEntity.find("name", "sub-" + other).firstResult();
            assertTrue(s.routing.contains("\"workflowDefinitionId\":" + defId), s.routing);
        });
    }

    /** Workflow content given as a JSON string (older packs) is accepted. */
    @Test
    void stringWorkflowContentIsAccepted() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        JsonNode pack = mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx));
        ObjectNode wf = (ObjectNode) pack.path("workflowDefinitions").get(0);
        wf.put("content", wf.get("content").toString());
        importExportService.importOrUpdatePack(pack);
        QuarkusTransaction.requiringNew().run(() -> {
            WorkflowDefinitionEntity def = WorkflowDefinitionEntity.find("name", "wf-" + sfx).firstResult();
            assertNotNull(def);
            assertEquals(1, def.currentVersion);
        });
    }

    /** A blank workflowDefinitionName next to a workflowDefinitionId is treated as absent. */
    @Test
    void blankWorkflowNameIsIgnoredWhenIdPresent() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        importExportService.importOrUpdatePack(mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx)));
        Long defId = QuarkusTransaction.requiringNew().call(() -> WorkflowDefinitionEntity
                .<WorkflowDefinitionEntity>find("name", "wf-" + sfx).firstResult().id);
        JsonNode pack = mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx)
                .replace("\"workflowDefinitionName\": \"wf-" + sfx + "\"",
                        "\"workflowDefinitionId\": " + defId + ", \"workflowDefinitionName\": \"\""));
        importExportService.importOrUpdatePack(pack);
        QuarkusTransaction.requiringNew().run(() -> {
            EventSubscriptionEntity sub = EventSubscriptionEntity.find("name", "sub-" + sfx).firstResult();
            assertTrue(sub.routing.contains("\"workflowDefinitionId\":" + defId), sub.routing);
            assertFalse(sub.routing.contains("workflowDefinitionName"), sub.routing);
        });
    }

    /** An invalid workflow aborts the whole pack: nothing is written. */
    @Test
    void invalidWorkflowRollsBackEverything() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        JsonNode pack = mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx)
                .replace("\"type\": \"end\"", "\"type\": \"END\""));
        assertThrows(ConfigValidationException.class, () -> importExportService.importOrUpdatePack(pack));
        QuarkusTransaction.requiringNew().run(() -> {
            assertNull(ActionTypeEntity.find("name", "at-" + sfx).firstResult());
            assertNull(WorkflowDefinitionEntity.find("name", "wf-" + sfx).firstResult());
        });
    }

    /** A subscription naming a workflow that exists nowhere is rejected. */
    @Test
    void unknownWorkflowNameIsRejected() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        JsonNode pack = mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx)
                .replace("\"workflowDefinitionName\": \"wf-" + sfx + "\"", "\"workflowDefinitionName\": \"nope\""));
        ConfigValidationException ex = assertThrows(ConfigValidationException.class,
                () -> importExportService.importOrUpdatePack(pack));
        assertTrue(ex.problemsByItem().containsKey("subscription/sub-" + sfx), ex.problemsByItem().toString());
    }

    /** The create-only import publishes workflows through the publisher (version 1). */
    @Test
    void importPackPublishesWorkflows() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        importExportService.importPack(mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx)));
        QuarkusTransaction.requiringNew().run(() -> {
            WorkflowDefinitionEntity def = WorkflowDefinitionEntity.find("name", "wf-" + sfx).firstResult();
            assertNotNull(def);
            assertEquals(1, def.currentVersion);
            assertEquals(1, WorkflowDefinitionVersionEntity.count("definitionId", def.id));
            EventSubscriptionEntity sub = EventSubscriptionEntity.find("name", "sub-" + sfx).firstResult();
            assertTrue(sub.routing.contains("\"workflowDefinitionId\":" + def.id), sub.routing);
        });
    }

    /** An invalid workflow in the create-only import writes nothing. */
    @Test
    void importPackRejectsInvalidWorkflow() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        JsonNode pack = mapper.readTree(PACK_TEMPLATE.replace("SFX", sfx)
                .replace("\"type\": \"end\"", "\"type\": \"END\""));
        assertThrows(ConfigValidationException.class, () -> importExportService.importPack(pack));
        QuarkusTransaction.requiringNew().run(() -> {
            assertNull(ActionTypeEntity.find("name", "at-" + sfx).firstResult());
            assertNull(WorkflowDefinitionEntity.find("name", "wf-" + sfx).firstResult());
        });
    }

    /** Re-applying unchanged workflow content does not publish a new version; changed content does. */
    @Test
    void reapplyPublishesOnlyWhenContentChanges() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        String json = PACK_TEMPLATE.replace("SFX", sfx);
        importExportService.importOrUpdatePack(mapper.readTree(json));
        importExportService.importOrUpdatePack(mapper.readTree(json));
        assertEquals(1, currentVersion("wf-" + sfx));
        importExportService.importOrUpdatePack(mapper.readTree(json.replace("\"name\": \"Do\"",
                "\"name\": \"Do it\"")));
        assertEquals(2, currentVersion("wf-" + sfx));
    }

    /** A node-mode action type carries its codeTemplate through import and export. */
    @Test
    void nodeActionTypeImportsAndExports() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        String code = "export async function run(){ return {}; }";
        ObjectNode pack = mapper.createObjectNode();
        ObjectNode at = pack.putArray("actionTypes").addObject();
        at.put("name", "node-" + sfx);
        at.put("executionMode", "node");
        at.put("codeTemplate", code);
        importExportService.importOrUpdatePack(pack);
        JsonNode exported = QuarkusTransaction.requiringNew().call(() -> {
            ActionTypeEntity entity = ActionTypeEntity.find("name", "node-" + sfx).firstResult();
            assertNotNull(entity);
            assertEquals("node", entity.executionMode);
            assertEquals(code, entity.codeTemplate);
            PackExportRequest request = new PackExportRequest();
            request.setName("export-" + sfx);
            request.setActionTypeIds(List.of(entity.id));
            return importExportService.exportPack(request);
        });
        JsonNode exportedType = exported.path("actionTypes").get(0);
        assertEquals("node", exportedType.path("executionMode").asString());
        assertEquals(code, exportedType.path("codeTemplate").asString());
    }

    private Integer currentVersion(String name) {
        return QuarkusTransaction.requiringNew().call(() -> WorkflowDefinitionEntity
                .<WorkflowDefinitionEntity>find("name", name).firstResult().currentVersion);
    }
}
