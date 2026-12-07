package io.apitomy.axiom.app.security;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * Verifies that {@link LocalApiGuard} protects the local API against DNS rebinding (Host check) and
 * cross-site request forgery (Origin check and custom header requirement), with the default configuration.
 */
@QuarkusTest
class LocalApiGuardTest {

    private static final String STATE_CHANGING_PATH = "/api/v1/expressions/evaluate";
    private static final String READ_PATH = "/api/v1/system/health";

    private static RequestSpecification jsonPost() {
        return given().contentType("application/json").body("{}");
    }

    @Test
    void foreignHostIsRejected() {
        given().header("Host", "evil.example:9191")
                .when().get(READ_PATH)
                .then().statusCode(403).body(containsString("Host"));
    }

    @Test
    void foreignHostIsRejectedForStaticUiPaths() {
        given().header("Host", "evil.example")
                .when().get("/index.html")
                .then().statusCode(403);
    }

    @Test
    void loopbackHostsAreAllowed() {
        given().header("Host", "localhost:1234").when().get(READ_PATH).then().statusCode(not(403));
        given().header("Host", "127.0.0.1").when().get(READ_PATH).then().statusCode(not(403));
        given().header("Host", "[::1]:9191").when().get(READ_PATH).then().statusCode(not(403));
        given().header("Host", "LOCALHOST").when().get(READ_PATH).then().statusCode(not(403));
    }

    @Test
    void crossOriginPostIsRejected() {
        jsonPost().header("Origin", "https://evil.example")
                .header("X-Axiom-Client", "axiom-ui")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(403).body(containsString("Origin"));
    }

    @Test
    void nullOriginPostIsRejected() {
        jsonPost().header("Origin", "null")
                .header("X-Axiom-Client", "axiom-ui")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(403);
    }

    @Test
    void crossOriginDeleteIsRejected() {
        given().header("Origin", "http://evil.example")
                .header("X-Axiom-Client", "axiom-ui")
                .when().delete("/api/v1/subjects/999999")
                .then().statusCode(403);
    }

    @Test
    void sameOriginPostWithoutClientHeaderIsRejected() {
        jsonPost().header("Host", "localhost:9191")
                .header("Origin", "http://localhost:9191")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(403).body(containsString("X-Axiom-Client"));
    }

    @Test
    void secFetchSitePostWithoutClientHeaderIsRejected() {
        jsonPost().header("Sec-Fetch-Site", "same-origin")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(403).body(containsString("X-Axiom-Client"));
    }

    @Test
    void secFetchSiteNoneDoesNotRequireClientHeader() {
        jsonPost().header("Sec-Fetch-Site", "none")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(not(403));
    }

    @Test
    void sameOriginPostWithClientHeaderPasses() {
        jsonPost().header("Host", "localhost:9191")
                .header("Origin", "http://localhost:9191")
                .header("X-Axiom-Client", "axiom-ui")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(not(403));
    }

    @Test
    void loopbackOriginOnOtherPortPasses() {
        // The Vite dev server (another port) proxies /api to the backend.
        jsonPost().header("Host", "localhost:9090")
                .header("Origin", "http://localhost:9191")
                .header("X-Axiom-Client", "axiom-ui")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(not(403));
    }

    @Test
    void sameOriginMatchIsSchemeAgnostic() {
        jsonPost().header("Host", "127.0.0.1:9191")
                .header("Origin", "https://127.0.0.1:9191")
                .header("X-Axiom-Client", "axiom-ui")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(not(403));
    }

    @Test
    void emptyClientHeaderIsRejected() {
        jsonPost().header("Origin", "http://localhost:9191")
                .header("X-Axiom-Client", " ")
                .when().post(STATE_CHANGING_PATH)
                .then().statusCode(403);
    }

    @Test
    void nonBrowserPostPasses() {
        jsonPost().when().post(STATE_CHANGING_PATH).then().statusCode(not(403));
    }

    @Test
    void getWithForeignOriginPasses() {
        given().header("Origin", "https://evil.example")
                .when().get(READ_PATH)
                .then().statusCode(200);
    }

    @Test
    void configuredHostIsNotAllowedByDefault() {
        given().header("Host", "axiom.example.com").when().get(READ_PATH).then().statusCode(403);
    }
}
