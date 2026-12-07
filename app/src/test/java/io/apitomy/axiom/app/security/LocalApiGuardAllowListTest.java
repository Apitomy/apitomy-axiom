package io.apitomy.axiom.app.security;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.not;

/**
 * Verifies the {@code axiom.security.allowed-hosts} and {@code axiom.security.allowed-origins} allow-lists.
 */
@QuarkusTest
@TestProfile(LocalApiGuardAllowListTest.AllowListProfile.class)
class LocalApiGuardAllowListTest {

    /** Configures one extra host and one extra origin. */
    public static class AllowListProfile implements QuarkusTestProfile {

        /**
         * Returns the allow-list configuration.
         *
         * @return the config overrides
         */
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "axiom.security.allowed-hosts", "axiom.example.com, Other.Example",
                    "axiom.security.allowed-origins", "https://tools.example.com");
        }
    }

    @Test
    void allowListedHostsPass() {
        given().header("Host", "axiom.example.com:9191").when().get("/api/v1/system/health")
                .then().statusCode(200);
        given().header("Host", "other.example").when().get("/api/v1/system/health")
                .then().statusCode(200);
    }

    @Test
    void otherHostsAreStillRejected() {
        given().header("Host", "evil.example").when().get("/api/v1/system/health").then().statusCode(403);
    }

    @Test
    void allowListedHostIsSameOrigin() {
        given().contentType("application/json").body("{}")
                .header("Host", "axiom.example.com:9191")
                .header("Origin", "http://axiom.example.com:9191")
                .header("X-Axiom-Client", "axiom-ui")
                .when().post("/api/v1/expressions/evaluate")
                .then().statusCode(not(403));
    }

    @Test
    void allowListedOriginPasses() {
        given().contentType("application/json").body("{}")
                .header("Origin", "https://tools.example.com")
                .header("X-Axiom-Client", "tools")
                .when().post("/api/v1/expressions/evaluate")
                .then().statusCode(not(403));
    }

    @Test
    void allowListedOriginStillNeedsClientHeader() {
        given().contentType("application/json").body("{}")
                .header("Origin", "https://tools.example.com")
                .when().post("/api/v1/expressions/evaluate")
                .then().statusCode(403);
    }
}
