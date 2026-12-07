package io.apitomy.axiom.app.security;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * Verifies {@code axiom.security.host-check.enabled=false}: any Host is accepted, while the Origin and
 * custom header checks stay active.
 */
@QuarkusTest
@TestProfile(LocalApiGuardHostCheckDisabledTest.HostCheckDisabledProfile.class)
class LocalApiGuardHostCheckDisabledTest {

    /** Disables the Host check. */
    public static class HostCheckDisabledProfile implements QuarkusTestProfile {

        /**
         * Returns the configuration disabling the Host check.
         *
         * @return the config overrides
         */
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("axiom.security.host-check.enabled", "false");
        }
    }

    @Test
    void anyHostIsAccepted() {
        given().header("Host", "axiom.lan:9191").when().get("/api/v1/system/health").then().statusCode(200);
    }

    @Test
    void sameOriginOnRemoteHostPasses() {
        given().contentType("application/json").body("{}")
                .header("Host", "axiom.lan:9191")
                .header("Origin", "http://axiom.lan:9191")
                .header("X-Axiom-Client", "axiom-ui")
                .when().post("/api/v1/expressions/evaluate")
                .then().statusCode(org.hamcrest.Matchers.not(403));
    }

    @Test
    void crossOriginPostIsStillRejected() {
        given().contentType("application/json").body("{}")
                .header("Origin", "https://evil.example")
                .header("X-Axiom-Client", "axiom-ui")
                .when().post("/api/v1/expressions/evaluate")
                .then().statusCode(403);
    }
}
