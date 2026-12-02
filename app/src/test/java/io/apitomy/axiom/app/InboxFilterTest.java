package io.apitomy.axiom.app;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * Tests the filters of {@code GET /inbox} and the workflow metadata returned on inbox items.
 */
@QuarkusTest
class InboxFilterTest {

    private static final String SUBJECTS_PATH = "/api/v1/subjects";
    private static final String WORKFLOWS_PATH = "/api/v1/workflow/definitions";
    private static final String INBOX_PATH = "/api/v1/inbox";

    private String suffix;
    private int subjectId;
    private int definitionId;
    private int runId;

    /**
     * Creates a subject with one workflow-created inbox item and one user-created inbox item.
     */
    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        subjectId = createSubject("Inbox Filter Subject " + suffix);
        definitionId = createHumanTaskWorkflow("Inbox Filter WF " + suffix);
        runId = given()
                .contentType(ContentType.JSON)
                .body("{\"workflowDefinitionId\": %d}".formatted(definitionId))
                .when().post(TestRunsResource.path(subjectId))
                .then().statusCode(200).body("status", equalTo("waiting"))
                .extract().path("id");

        given()
                .contentType(ContentType.JSON)
                .body("""
                    {"subjectId": %d, "actionType": "manual-review-%s",
                     "humanContext": {"title": "Check the zebra %s"}}
                    """.formatted(subjectId, suffix, suffix))
                .when().post(INBOX_PATH)
                .then().statusCode(anyOf(equalTo(200), equalTo(201)));
    }

    @Test
    void testWorkflowItemCarriesWorkflowMetadata() {
        given()
                .queryParam("workflowRunId", runId)
                .when().get(INBOX_PATH)
                .then()
                    .statusCode(200)
                    .body("totalCount", equalTo(1))
                    .body("items[0].source", equalTo("workflow"))
                    .body("items[0].workflowRunId", equalTo(runId))
                    .body("items[0].nodeId", equalTo("ht1"))
                    .body("items[0].workflowDefinitionId", equalTo(definitionId))
                    .body("items[0].workflowName", equalTo("Inbox Filter WF " + suffix));
    }

    @Test
    void testFilterBySubjectAndSource() {
        given().queryParam("subjectId", subjectId)
                .when().get(INBOX_PATH)
                .then().statusCode(200).body("totalCount", equalTo(2));

        given().queryParam("subjectId", subjectId).queryParam("source", "user")
                .when().get(INBOX_PATH)
                .then().statusCode(200)
                    .body("totalCount", equalTo(1))
                    .body("items[0].source", equalTo("user"))
                    .body("items[0].workflowRunId", nullValue());

        given().queryParam("subjectId", subjectId).queryParam("source", "workflow")
                .when().get(INBOX_PATH)
                .then().statusCode(200)
                    .body("totalCount", equalTo(1))
                    .body("items[0].source", equalTo("workflow"));
    }

    @Test
    void testInvalidSourceReturns400() {
        given().queryParam("source", "bogus")
                .when().get(INBOX_PATH)
                .then().statusCode(400);
    }

    @Test
    void testFilterByDefinition() {
        given().queryParam("definitionId", definitionId)
                .when().get(INBOX_PATH)
                .then().statusCode(200)
                    .body("totalCount", equalTo(1))
                    .body("items[0].workflowRunId", equalTo(runId));
    }

    @Test
    void testFilterByActionType() {
        given().queryParam("actionType", "manual-review-" + suffix)
                .when().get(INBOX_PATH)
                .then().statusCode(200)
                    .body("totalCount", equalTo(1))
                    .body("items[0].subjectId", equalTo(subjectId));
    }

    @Test
    void testSearchIsCaseInsensitiveOverTitle() {
        given().queryParam("search", "ZEBRA " + suffix.toUpperCase())
                .when().get(INBOX_PATH)
                .then().statusCode(200)
                    .body("totalCount", equalTo(1))
                    .body("items[0].humanContext.title", equalTo("Check the zebra " + suffix));
    }

    @Test
    void testFiltersCombine() {
        given().queryParam("subjectId", subjectId)
                .queryParam("source", "workflow")
                .queryParam("search", "zebra")
                .when().get(INBOX_PATH)
                .then().statusCode(200).body("totalCount", equalTo(0));
    }

    private int createSubject(String name) {
        return given()
                .contentType(ContentType.JSON)
                .body("""
                    {"name": "%s", "type": "other", "ref": "test/%s"}
                    """.formatted(name, name.toLowerCase().replace(" ", "-")))
                .when().post(SUBJECTS_PATH)
                .then().statusCode(200)
                .extract().path("id");
    }

    private int createHumanTaskWorkflow(String name) {
        int id = given()
                .contentType(ContentType.JSON)
                .body("{\"name\": \"%s\"}".formatted(name))
                .when().post(WORKFLOWS_PATH)
                .then().statusCode(200)
                .extract().path("id");
        given()
                .contentType(ContentType.JSON)
                .body("""
                    {
                        "id": "wf-human", "name": "Human",
                        "nodes": [
                            {"id": "s1", "type": "start", "name": "Start",
                             "config": {}, "position": {"x": 100, "y": 100}},
                            {"id": "ht1", "type": "human-task", "name": "Approve",
                             "config": {"description": "Approve the request",
                                        "outputs": [{"name": "approved", "type": "boolean",
                                                     "required": true, "label": "Approve?"}]},
                             "position": {"x": 100, "y": 200}},
                            {"id": "e1", "type": "end", "name": "End",
                             "config": {}, "position": {"x": 100, "y": 300}}
                        ],
                        "edges": [
                            {"id": "edge1", "source": "s1", "target": "ht1", "priority": 0, "isDefault": true},
                            {"id": "edge2", "source": "ht1", "target": "e1", "priority": 0, "isDefault": true}
                        ]
                    }
                    """)
                .when().put(WORKFLOWS_PATH + "/" + id + "/content")
                .then().statusCode(204);
        given().when().post(WORKFLOWS_PATH + "/" + id + "/publish").then().statusCode(200);
        return id;
    }
}
