package io.apitomy.axiom.events.jira.v2;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import io.apitomy.axiom.core.entities.EventSourceEntity;
import io.apitomy.axiom.core.events.model.NormalizedEvent;
import io.apitomy.axiom.events.core.ApiResult;
import io.apitomy.axiom.events.core.EventStreamService;
import io.apitomy.axiom.events.core.IngestTally;
import io.apitomy.axiom.events.core.PersistOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link JiraEventSourcePoller} checkpoint and pagination behaviour,
 * using a controlled in-memory Jira API stub and event stream.
 */
class JiraEventSourcePollerTest {

    private static final ObjectMapper MAPPER = new JsonMapper();
    private static final String SOURCE_ID = "jira-test";
    private static final String BASE_URL = "https://example.atlassian.net";
    private static final Instant SINCE = Instant.parse("2026-10-01T10:00:00Z");
    private static final Instant WINDOW_START = Instant.parse("2026-10-01T10:05:00Z");

    private StubApiClient api;
    private RecordingStream stream;
    private JiraEventSourcePoller poller;

    @BeforeEach
    void setUp() {
        api = new StubApiClient();
        stream = new RecordingStream();
        poller = new JiraEventSourcePoller();
        poller.apiClient = api;
        poller.normalizer = new ValidatingJiraNormalizer(MAPPER);
        poller.eventStreamService = stream;
        poller.environmentResolver = new StubResolver(Map.of());
    }

    @Test
    void canInstantiate() {
        assertNotNull(new JiraEventSourcePoller());
    }

    @Test
    void apiFailure_doesNotAdvanceCheckpoint() {
        api.pages.add(ApiResult.httpError(503, "POST", "url", null, "down"));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertFalse(result.complete());
        assertNull(result.checkpoint());
        assertNotNull(result.errorMessage());
    }

    @Test
    void multiplePages_allIssuesIngested_checkpointIsWindowStart() {
        api.pages.add(page(issues(0, 100, "2026-10-01T10:01:00.000+0000"), "tok2"));
        api.pages.add(page(issues(100, 150, "2026-10-01T10:02:00.000+0000"), null));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertTrue(result.complete());
        assertEquals(WINDOW_START, result.checkpoint());
        assertEquals(150, result.issuesProcessed());
        assertEquals(150, stream.ids.size());
        assertEquals(List.of("<first>", "tok2"), api.tokens);
    }

    @Test
    void invalidEventsAreCountedForPollLog() {
        api.pages.add(page(issues(0, 3, "2026-10-01T10:01:00.000+0000"), null));
        stream.invalidIds.add("P-1-created");
        IngestTally tally = new IngestTally();

        JiraEventSourcePoller.WindowResult result = poller.ingestWindow(SOURCE_ID, BASE_URL, List.of("P"),
                SINCE, "a:b", WINDOW_START, tally);

        assertTrue(result.complete());
        assertEquals(3, result.eventsIngested());
        assertEquals(1, tally.invalid());
        assertEquals("Polled 1 projects, 3 issues (1 failed schema validation)",
                JiraEventSourcePoller.successMessage(1, 3, tally));
    }

    @Test
    void pollLogMessageHasNoSuffixWhenAllValid() {
        IngestTally tally = new IngestTally();
        tally.record(PersistOutcome.PERSISTED);

        assertEquals("Polled 1 projects, 3 issues", JiraEventSourcePoller.successMessage(1, 3, tally));
    }

    @Test
    void laterPageFailure_doesNotAdvance_andRetryIngestsWithoutDuplicates() {
        api.pages.add(page(issues(0, 100, "2026-10-01T10:01:00.000+0000"), "tok2"));
        api.pages.add(ApiResult.httpError(500, "POST", "url", null, "boom"));

        JiraEventSourcePoller.WindowResult failed = ingest();
        assertFalse(failed.complete());
        assertNull(failed.checkpoint());

        api.pages.add(page(issues(0, 100, "2026-10-01T10:01:00.000+0000"), "tok2"));
        api.pages.add(page(issues(100, 150, "2026-10-01T10:02:00.000+0000"), null));
        JiraEventSourcePoller.WindowResult retried = ingest();

        assertTrue(retried.complete());
        assertEquals(150, stream.ids.size());
        assertEquals(50, retried.eventsIngested());
    }

    @Test
    void shutdownMidIngestion_doesNotAdvanceCheckpoint() {
        api.pages.add(page(issues(0, 10, "2026-10-01T10:01:00.000+0000"), null));
        stream.onPersist = () -> poller.onShutdown();

        JiraEventSourcePoller.WindowResult result = ingest();

        assertFalse(result.complete());
        assertNull(result.checkpoint());
        assertEquals(1, stream.ids.size());
    }

    @Test
    void persistFailure_doesNotAdvanceCheckpoint() {
        api.pages.add(page(issues(0, 3, "2026-10-01T10:01:00.000+0000"), null));
        stream.failOn = "P-1-created";

        JiraEventSourcePoller.WindowResult result = ingest();

        assertFalse(result.complete());
        assertNull(result.checkpoint());
    }

    @Test
    void pageCapHit_doesNotAdvanceCheckpoint() {
        poller.maxSearchPages = 2;
        api.pages.add(page(issues(0, 2, "2026-10-01T10:01:00.000+0000"), "tok2"));
        api.pages.add(page(issues(2, 4, "2026-10-01T10:02:00.000+0000"), "tok3"));
        api.pages.add(page(issues(4, 6, "2026-10-01T10:03:00.000+0000"), null));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertFalse(result.complete());
        assertNull(result.checkpoint());
        assertTrue(result.errorMessage().contains("cap"));
        assertEquals(4, stream.ids.size());
    }

    @Test
    void defaultPageCap_isGenerous() {
        assertEquals(200, new JiraEventSourcePoller().maxSearchPages);
    }

    @Test
    void changelogNotFound_usesEmbeddedChangelogAndCompletes() {
        api.pages.add(page(List.of(truncatedIssue("P-9")), null));
        api.changelogs.put("P-9", ApiResult.httpError(404, "GET", "url", null, "gone"));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertTrue(result.complete());
        assertEquals(WINDOW_START, result.checkpoint());
        assertEquals(Set.of("P-9-1"), stream.ids);
    }

    @Test
    void changelogForbidden_usesEmbeddedChangelogAndCompletes() {
        api.pages.add(page(List.of(truncatedIssue("P-9")), null));
        api.changelogs.put("P-9", ApiResult.httpError(403, "GET", "url", null, "no"));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertTrue(result.complete());
        assertEquals(Set.of("P-9-1"), stream.ids);
    }

    @Test
    void changelogServerError_abortsWindow() {
        api.pages.add(page(List.of(truncatedIssue("P-9")), null));
        api.changelogs.put("P-9", ApiResult.httpError(503, "GET", "url", null, "down"));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertFalse(result.complete());
        assertNull(result.checkpoint());
    }

    @Test
    void changelogRateLimited_abortsWindow() {
        api.pages.add(page(List.of(truncatedIssue("P-9")), null));
        api.changelogs.put("P-9", ApiResult.httpError(429, "GET", "url", null, "slow down"));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertFalse(result.complete());
        assertNull(result.checkpoint());
    }

    @Test
    void changelogNetworkError_abortsWindow() {
        api.pages.add(page(List.of(truncatedIssue("P-9")), null));
        api.changelogs.put("P-9", ApiResult.exception(new java.io.IOException("reset"), "GET", "url", null));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertFalse(result.complete());
        assertNull(result.checkpoint());
    }

    @Test
    void notLastPageWithoutToken_completesWindow() {
        ObjectNode data = MAPPER.createObjectNode();
        data.putArray("issues").add(issue("P-1", "2026-10-01T10:01:00.000+0000",
                "2026-10-01T10:01:00.000+0000"));
        data.put("isLast", false);
        api.pages.add(ApiResult.ok(data, "POST", "url", null, null));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertTrue(result.complete());
        assertEquals(Set.of("P-1-created"), stream.ids);
    }

    @Test
    void changeExactlyAtCheckpoint_isIngested() {
        api.pages.add(page(issues(0, 1, "2026-10-01T10:00:00.000+0000"), null));

        ingest();

        assertEquals(Set.of("P-0-created"), stream.ids);
    }

    @Test
    void truncatedChangelog_fetchesFullChangelog() {
        ObjectNode issue = issue("P-9", "2026-09-01T00:00:00.000+0000", "2026-10-01T10:03:00.000+0000");
        ObjectNode changelog = issue.putObject("changelog");
        changelog.put("startAt", 0);
        changelog.put("maxResults", 1);
        changelog.put("total", 2);
        changelog.putArray("histories").add(history("1", "2026-09-02T00:00:00.000+0000"));
        ArrayNode all = MAPPER.createArrayNode();
        all.add(history("1", "2026-09-02T00:00:00.000+0000"));
        all.add(history("2", "2026-10-01T10:03:00.000+0000"));
        api.changelogs.put("P-9", ApiResult.ok(all, "GET", "url", null, null));
        api.pages.add(page(List.of(issue), null));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertTrue(result.complete());
        assertEquals(Set.of("P-9-2"), stream.ids);
    }

    @Test
    void failedAttempt_isNotDueAgainBeforeInterval() {
        EventSourceEntity entity = new EventSourceEntity();
        entity.id = SOURCE_ID;
        entity.pollInterval = 60;
        entity.lastPolledAt = SINCE;
        Instant attempt = SINCE.plusSeconds(120);

        poller.recordAttempt(SOURCE_ID, attempt);

        assertFalse(poller.isDue(entity, attempt.plusSeconds(30)));
        assertTrue(poller.isDue(entity, attempt.plusSeconds(61)));
    }

    // -- helpers ----------------------------------------------------------------

    @Test
    void statusLookup_usesCategoriesFromJira() {
        api.statuses = ApiResult.ok(JiraFixtures.load("jira-statuses.json"), "GET", "status", null, null);

        JiraNormalizationContext context = poller.buildContext(BASE_URL, "a:b", List.of());

        assertTrue(context.statusCategories().isDone("10500", "Shipped"));
        assertEquals(0, api.fieldCalls);
    }

    @Test
    void statusLookupFailure_fallsBackToNameMatching() {
        api.statuses = ApiResult.httpError(500, "GET", "status", null, "down");

        JiraNormalizationContext context = poller.buildContext(BASE_URL, "a:b", List.of());

        assertTrue(context.statusCategories().isEmpty());
        assertTrue(context.statusCategories().isDone(null, "Closed"));
    }

    @Test
    void extraFields_areResolvedToIds_andUnknownNamesIgnored() {
        api.fields = ApiResult.ok(JiraFixtures.load("jira-fields.json"), "GET", "field", null, null);

        JiraNormalizationContext context = poller.buildContext(BASE_URL, "a:b",
                List.of("Story Points", "No Such Field"));

        assertEquals(Map.of("Story Points", "customfield_10028"), context.extraFields());
    }

    @Test
    void fieldLookupFailure_keepsNamesWithoutIds() {
        api.fields = ApiResult.httpError(500, "GET", "field", null, "down");

        JiraNormalizationContext context = poller.buildContext(BASE_URL, "a:b", List.of("Story Points"));

        assertTrue(context.extraFields().containsKey("Story Points"));
        assertNull(context.extraFields().get("Story Points"));
        assertEquals(List.of(), context.extraFieldIds());
    }

    @Test
    void extraFieldIds_arePassedToSearch() {
        api.pages.add(page(issues(0, 1, "2026-10-01T10:01:00.000+0000"), null));

        poller.ingestWindow(SOURCE_ID, BASE_URL, List.of("P"), SINCE, "a:b", WINDOW_START,
                new JiraNormalizationContext(JiraStatusCategories.empty(), Map.of("Story Points", "customfield_10028")));

        assertEquals(List.of("customfield_10028"), api.extraFieldIdRequests.get(0));
    }

    @Test
    void incompleteCommentList_fetchesAllComments() {
        api.pages.add(page(List.of(JiraFixtures.load("ipt-1001-issue.json")), null));
        api.comments.put("IPT-1001", ApiResult.ok(JiraFixtures.load("ipt-1001-comments.json").path("comments"),
                "GET", "comment", null, null));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertTrue(result.complete());
        assertTrue(stream.ids.containsAll(List.of("IPT-1001-comment-3001", "IPT-1001-comment-3002",
                "IPT-1001-comment-3003",
                "IPT-1001-comment-3002-updated-" + Instant.parse("2026-10-20T09:35:00Z").toEpochMilli())),
                stream.ids.toString());
    }

    @Test
    void commentFetchServerError_abortsWindow() {
        api.pages.add(page(List.of(JiraFixtures.load("ipt-1001-issue.json")), null));
        api.comments.put("IPT-1001", ApiResult.httpError(503, "GET", "comment", null, "down"));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertFalse(result.complete());
        assertNull(result.checkpoint());
        assertTrue(result.errorMessage().contains("comments"), result.errorMessage());
    }

    @Test
    void commentFetchNotFound_usesEmbeddedComments() {
        api.pages.add(page(List.of(JiraFixtures.load("ipt-1001-issue.json")), null));
        api.comments.put("IPT-1001", ApiResult.httpError(404, "GET", "comment", null, "gone"));

        JiraEventSourcePoller.WindowResult result = ingest();

        assertTrue(result.complete());
        assertTrue(stream.ids.contains("IPT-1001-comment-3001"));
        assertFalse(stream.ids.contains("IPT-1001-comment-3002"));
    }

    @Test
    void authCheck_succeeds_returnsNull() {
        assertNull(poller.checkAuthentication(BASE_URL, "a:b"));
        assertEquals(List.of("a:b"), api.myselfCredentials);
    }

    @Test
    void authCheck_unauthorized_returnsError() {
        api.myself = ApiResult.httpError(401, "GET", "myself", null, "Unauthorized");

        String error = poller.checkAuthentication(BASE_URL, "a:b");

        assertNotNull(error);
        assertTrue(error.contains("401"), error);
        assertTrue(error.contains("email"), error);
    }

    @Test
    void authCheck_networkError_returnsError() {
        api.myself = ApiResult.exception(new java.io.IOException("refused"), "GET", "myself", null);

        String error = poller.checkAuthentication(BASE_URL, "a:b");

        assertNotNull(error);
        assertTrue(error.contains("refused"), error);
    }

    @Test
    void email_plainValue_isUsedAsIs() {
        assertEquals("user@example.com", poller.resolveEmail(config("{\"email\":\" user@example.com \"}")));
    }

    @Test
    void email_secretReference_isResolved() {
        poller.environmentResolver = new StubResolver(Map.of("JIRA_EMAIL", "secret@example.com"));

        assertEquals("secret@example.com", poller.resolveEmail(config("{\"email\":\"${secret:JIRA_EMAIL}\"}")));
    }

    @Test
    void email_missingSecret_throws() {
        poller.environmentResolver = new StubResolver(Map.of());

        assertThrows(io.apitomy.axiom.core.services.MissingSecretException.class,
                () -> poller.resolveEmail(config("{\"email\":\"${secret:NOPE}\"}")));
    }

    @Test
    void email_absent_returnsNull() {
        assertNull(poller.resolveEmail(config("{\"projects\":[\"P\"]}")));
        assertNull(poller.resolveEmail(config("{\"email\":\"\"}")));
    }

    @Test
    void token_configuredSecret_isResolved() {
        poller.environmentResolver = new StubResolver(Map.of("MY_JIRA", "tok"));

        assertEquals("tok", poller.resolveToken(source("MY_JIRA")));
    }

    @Test
    void token_expiredConfiguredSecret_throws() {
        StubResolver resolver = new StubResolver(Map.of("MY_JIRA", "tok"));
        resolver.expired.add("MY_JIRA");
        poller.environmentResolver = resolver;

        assertThrows(io.apitomy.axiom.core.services.ExpiredSecretException.class,
                () -> poller.resolveToken(source("MY_JIRA")));
    }

    @Test
    void token_missingConfiguredSecret_throwsInsteadOfFallingBack() {
        poller.environmentResolver = new StubResolver(Map.of("JIRA_API_TOKEN", "default"));

        assertThrows(io.apitomy.axiom.core.services.MissingSecretException.class,
                () -> poller.resolveToken(source("DELETED")));
    }

    @Test
    void token_noConfiguredSecret_usesDefaultSecret() {
        poller.environmentResolver = new StubResolver(Map.of("JIRA_API_TOKEN", "default"));

        assertEquals("default", poller.resolveToken(source(null)));
    }

    @Test
    void token_expiredDefaultSecret_throws() {
        StubResolver resolver = new StubResolver(Map.of("JIRA_API_TOKEN", "default"));
        resolver.expired.add("JIRA_API_TOKEN");
        poller.environmentResolver = resolver;

        assertThrows(io.apitomy.axiom.core.services.ExpiredSecretException.class,
                () -> poller.resolveToken(source(null)));
    }

    private static EventSourceEntity source(String secretName) {
        EventSourceEntity es = new EventSourceEntity();
        es.id = SOURCE_ID;
        es.secretName = secretName;
        return es;
    }

    private static JsonNode config(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** Environment resolver stub that resolves {@code ${secret:NAME}} from an in-memory map. */
    static class StubResolver extends io.apitomy.axiom.core.services.EnvironmentResolver {
        private final Map<String, String> secrets;
        final Set<String> expired = new HashSet<>();

        StubResolver(Map<String, String> secrets) {
            this.secrets = secrets;
        }

        @Override
        public String resolveValue(String value) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\$\\{secret:([^}]+)}").matcher(value);
            if (!m.matches()) {
                return value;
            }
            String v = secrets.get(m.group(1));
            if (v == null) {
                throw new io.apitomy.axiom.core.services.MissingSecretException(
                        "Secret '" + m.group(1) + "' does not exist");
            }
            return v;
        }

        @Override
        public String resolveSecretIfPresent(String name) {
            if (expired.contains(name)) {
                throw new io.apitomy.axiom.core.services.ExpiredSecretException(name, Instant.EPOCH);
            }
            return secrets.get(name);
        }
    }

    private JiraEventSourcePoller.WindowResult ingest() {
        return poller.ingestWindow(SOURCE_ID, BASE_URL, List.of("P"), SINCE, "a:b", WINDOW_START);
    }

    private static ApiResult page(List<JsonNode> issues, String nextPageToken) {
        ObjectNode data = MAPPER.createObjectNode();
        ArrayNode arr = data.putArray("issues");
        issues.forEach(arr::add);
        if (nextPageToken != null) {
            data.put("nextPageToken", nextPageToken);
        } else {
            data.put("isLast", true);
        }
        return ApiResult.ok(data, "POST", "url", null, null);
    }

    private static List<JsonNode> issues(int from, int to, String timestamp) {
        List<JsonNode> list = new ArrayList<>();
        for (int i = from; i < to; i++) {
            list.add(issue("P-" + i, timestamp, timestamp));
        }
        return list;
    }

    private static ObjectNode issue(String key, String created, String updated) {
        ObjectNode issue = MAPPER.createObjectNode();
        issue.put("id", key);
        issue.put("key", key);
        ObjectNode fields = issue.putObject("fields");
        fields.put("summary", "Summary " + key);
        fields.put("created", created);
        fields.put("updated", updated);
        ObjectNode status = fields.putObject("status");
        status.put("name", "To Do");
        status.putObject("statusCategory").put("key", "new");
        fields.putObject("reporter").put("accountId", "r").put("displayName", "r");
        fields.putArray("labels");
        fields.putNull("assignee");
        return issue;
    }

    private static ObjectNode truncatedIssue(String key) {
        ObjectNode issue = issue(key, "2026-09-01T00:00:00.000+0000", "2026-10-01T10:03:00.000+0000");
        ObjectNode changelog = issue.putObject("changelog");
        changelog.put("startAt", 0);
        changelog.put("maxResults", 1);
        changelog.put("total", 2);
        changelog.putArray("histories").add(history("1", "2026-10-01T10:03:00.000+0000"));
        return issue;
    }

    private static ObjectNode history(String id, String created) {
        ObjectNode history = MAPPER.createObjectNode();
        history.put("id", id);
        history.put("created", created);
        history.putObject("author").put("accountId", "a").put("displayName", "a");
        ObjectNode item = history.putArray("items").addObject();
        item.put("field", "summary");
        item.put("fromString", "old");
        item.put("toString", "new " + id);
        return history;
    }

    /** Jira API stub serving queued search pages and per-issue changelogs. */
    static class StubApiClient extends JiraEventsApiClient {
        final Deque<ApiResult> pages = new ArrayDeque<>();
        final Map<String, ApiResult> changelogs = new HashMap<>();
        final List<String> tokens = new ArrayList<>();
        final Map<String, ApiResult> comments = new HashMap<>();
        final List<List<String>> extraFieldIdRequests = new ArrayList<>();
        ApiResult statuses = ApiResult.ok(MAPPER.createArrayNode(), "GET", "status", null, null);
        ApiResult fields = ApiResult.ok(MAPPER.createArrayNode(), "GET", "field", null, null);
        int fieldCalls;
        ApiResult myself = ApiResult.ok(MAPPER.createObjectNode().put("active", true), "GET", "myself", null, null);
        final List<String> myselfCredentials = new ArrayList<>();

        @Override
        public ApiResult fetchMyself(String baseUrl, String credentials) {
            myselfCredentials.add(credentials);
            return myself;
        }

        @Override
        public ApiResult fetchIssueComments(String baseUrl, String issueKey, String credentials) {
            return comments.get(issueKey);
        }

        @Override
        public ApiResult fetchStatuses(String baseUrl, String credentials) {
            return statuses;
        }

        @Override
        public ApiResult fetchFields(String baseUrl, String credentials) {
            fieldCalls++;
            return fields;
        }

        @Override
        public ApiResult fetchIssuesPage(String baseUrl, List<String> projects, Instant since,
                                         String credentials, String nextPageToken, List<String> extraFieldIds) {
            extraFieldIdRequests.add(extraFieldIds);
            tokens.add(nextPageToken == null ? "<first>" : nextPageToken);
            return pages.removeFirst();
        }

        @Override
        public ApiResult fetchFullChangelog(String baseUrl, String issueKey, String credentials) {
            return changelogs.get(issueKey);
        }
    }

    /** In-memory event stream that dedupes by sourceEventId like the real service. */
    static class RecordingStream extends EventStreamService {
        final Set<String> ids = new LinkedHashSet<>();
        final Set<String> invalidIds = new HashSet<>();
        int attempts;
        String failOn;
        Runnable onPersist;

        @Override
        public PersistOutcome persistEvent(NormalizedEvent event) {
            attempts++;
            if (event.sourceEventId().equals(failOn)) {
                throw new IllegalStateException("db down");
            }
            boolean added = ids.add(event.sourceEventId());
            if (onPersist != null) {
                onPersist.run();
            }
            if (!added) {
                return PersistOutcome.DUPLICATE;
            }
            return invalidIds.contains(event.sourceEventId())
                    ? PersistOutcome.PERSISTED_INVALID : PersistOutcome.PERSISTED;
        }
    }
}
