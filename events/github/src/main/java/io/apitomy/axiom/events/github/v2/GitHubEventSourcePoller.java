package io.apitomy.axiom.events.github.v2;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.apitomy.axiom.core.entities.EventSourcePollLogEntity;
import io.apitomy.axiom.core.entities.EventSourceEntity;
import io.apitomy.axiom.core.events.model.NormalizedEvent;
import io.apitomy.axiom.core.services.EnvironmentResolver;
import io.apitomy.axiom.core.services.MissingSecretException;
import io.apitomy.axiom.events.core.EventStreamService;
import io.apitomy.axiom.events.core.IngestTally;
import io.apitomy.axiom.events.core.PersistOutcome;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class

GitHubEventSourcePoller {

    private static final Logger LOG = Logger.getLogger(GitHubEventSourcePoller.class);
    private static final int DEFAULT_POLL_INTERVAL = 60;
    private static final int TICK_INTERVAL = 10;

    @Inject
    GitHubEventsApiClient apiClient;

    @Inject
    GitHubEventNormalizerV2 normalizer;

    @Inject
    EventStreamService eventStreamService;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    EnvironmentResolver environmentResolver;

    private volatile boolean shuttingDown = false;

    // Track ETag per event source+repo for conditional polling
    // Key: "eventSourceId:owner/repo"
    private final Map<String, String> etagCache = new ConcurrentHashMap<>();

    @PreDestroy
    void onShutdown() {
        shuttingDown = true;
    }

    @Scheduled(every = "${axiom.github-v2.tick-interval:" + TICK_INTERVAL + "s}",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void poll() {
        if (shuttingDown) return;

        List<EventSourceEntity> eventSources = EventSourceEntity
                .list("sourceType = ?1 and enabled = ?2", "github", true);

        if (eventSources.isEmpty()) return;

        Instant now = Instant.now();
        for (EventSourceEntity eventSource : eventSources) {
            if (isDue(eventSource, now)) {
                pollEventSource(eventSource);
            }
        }
    }

    private boolean isDue(EventSourceEntity eventSource, Instant now) {
        if (eventSource.lastPolledAt == null) return true;
        int interval = eventSource.pollInterval != null ? eventSource.pollInterval : DEFAULT_POLL_INTERVAL;
        return now.isAfter(eventSource.lastPolledAt.plusSeconds(interval));
    }

    private void pollEventSource(EventSourceEntity eventSource) {
        long startMs = System.currentTimeMillis();
        String token;
        try {
            token = resolveToken(eventSource);
        } catch (MissingSecretException e) {
            LOG.warnf("Invalid GitHub credentials for event source %s: %s", eventSource.id, e.getMessage());
            recordPollLog(eventSource.id, "error", "Invalid GitHub credentials",
                    e.getMessage(), 0, System.currentTimeMillis() - startMs);
            return;
        }
        List<String> repositories;
        try {
            JsonNode config = objectMapper.readTree(eventSource.configuration);
            JsonNode reposNode = config.path("repositories");
            if (!reposNode.isArray() || reposNode.isEmpty()) {
                LOG.warnf("Event source %s has no repositories configured", eventSource.id);
                recordPollLog(eventSource.id, "error", "No repositories configured",
                        null, 0, System.currentTimeMillis() - startMs);
                return;
            }
            repositories = new java.util.ArrayList<>();
            for (JsonNode repo : reposNode) {
                repositories.add(repo.asString());
            }
        } catch (Exception e) {
            LOG.warnf(e, "Failed to parse configuration for event source %s", eventSource.id);
            recordPollLog(eventSource.id, "error", "Configuration error",
                    e.getMessage(), 0, System.currentTimeMillis() - startMs);
            return;
        }

        // The stored baseUrl may be the web URL, a repository page, the API URL, etc.
        // Resolve it to the web URL (for event refs) and the REST API URL (for polling).
        GitHubUrls urls;
        try {
            urls = GitHubUrls.resolve(eventSource.baseUrl);
        } catch (IllegalArgumentException e) {
            LOG.warnf("Invalid base URL for event source %s: %s", eventSource.id, e.getMessage());
            recordPollLog(eventSource.id, "error", "Configuration error",
                    e.getMessage(), 0, System.currentTimeMillis() - startMs);
            return;
        }
        String apiBaseUrl = urls.apiBaseUrl();
        String htmlBaseUrl = urls.webBaseUrl();

        int totalIngested = 0;
        IngestTally tally = new IngestTally();
        StringBuilder errors = new StringBuilder();
        for (String repoFullName : repositories) {
            if (shuttingDown) break;
            String[] parts = repoFullName.split("/");
            if (parts.length != 2) {
                LOG.warnf("Invalid repository format '%s' in event source %s, expected 'owner/repo'",
                        repoFullName, eventSource.id);
                if (!errors.isEmpty()) errors.append("; ");
                errors.append("Invalid repo format: ").append(repoFullName);
                continue;
            }
            int ingested = pollRepository(eventSource.id, parts[0], parts[1], token, apiBaseUrl, htmlBaseUrl,
                    errors, tally);
            totalIngested += ingested;
        }

        updateLastPolledAt(eventSource.id);
        long duration = System.currentTimeMillis() - startMs;

        if (errors.isEmpty()) {
            recordPollLog(eventSource.id, "success",
                    successMessage(repositories.size(), tally),
                    null, totalIngested, duration);
        } else {
            recordPollLog(eventSource.id, "error",
                    errorMessage(repositories.size(), tally),
                    errors.toString(), totalIngested, duration);
        }

        LOG.infof("Polled event source %s: %d events ingested across %d repositories",
                eventSource.id, totalIngested, repositories.size());
    }

    /**
     * Builds the poll-log message for a successful poll.
     *
     * @param repositoryCount number of configured repositories
     * @param tally persist outcomes of the poll
     * @return the message
     */
    static String successMessage(int repositoryCount, IngestTally tally) {
        return "Polled " + repositoryCount + " repositories" + tally.validationSuffix();
    }

    /**
     * Builds the poll-log message for a poll with errors.
     *
     * @param repositoryCount number of configured repositories
     * @param tally persist outcomes of the poll
     * @return the message
     */
    static String errorMessage(int repositoryCount, IngestTally tally) {
        return "Polled " + repositoryCount + " repositories with errors" + tally.validationSuffix();
    }

    /**
     * Polls one repository and ingests the events that are not yet in the event stream.
     *
     * <p>All event IDs of the page are looked up in the stream with one indexed query, and events already
     * stored are skipped before normalization and PR backfill. After a restart (which loses the in-memory
     * ETag) this keeps the first poll cheap. The full PR is only fetched for PR events whose action is
     * supported, so unsupported events cost no API calls either.</p>
     *
     * <p>If storing an event fails, the remaining events are left for the next poll, and the ETag is not
     * updated so that the next request is not answered with a 304.</p>
     *
     * @param eventSourceId the event source identifier
     * @param owner the repository owner
     * @param repo the repository name
     * @param token the GitHub token, or null
     * @param apiBaseUrl the GitHub REST API base URL
     * @param htmlBaseUrl the GitHub web base URL (for event refs)
     * @param errors collects error descriptions for the poll log
     * @return the number of events stored
     */
    int pollRepository(String eventSourceId, String owner, String repo,
                       String token, String apiBaseUrl, String htmlBaseUrl,
                       StringBuilder errors) {
        return pollRepository(eventSourceId, owner, repo, token, apiBaseUrl, htmlBaseUrl, errors,
                new IngestTally());
    }

    /**
     * Polls one repository, recording each persist outcome in the given tally.
     *
     * @param eventSourceId the event source identifier
     * @param owner the repository owner
     * @param repo the repository name
     * @param token the GitHub token, or null
     * @param apiBaseUrl the GitHub REST API base URL
     * @param htmlBaseUrl the GitHub web base URL (for event refs)
     * @param errors collects error descriptions for the poll log
     * @param tally collects persist outcomes for the poll log
     * @return the number of events stored
     * @see #pollRepository(String, String, String, String, String, String, StringBuilder)
     */
    int pollRepository(String eventSourceId, String owner, String repo,
                       String token, String apiBaseUrl, String htmlBaseUrl,
                       StringBuilder errors, IngestTally tally) {
        String repository = owner + "/" + repo;
        String cacheKey = eventSourceId + ":" + repository;
        String etag = etagCache.get(cacheKey);

        GitHubEventsApiClient.EventsPollResult result = apiClient.fetchRepositoryEvents(
                apiBaseUrl, owner, repo, token, etag);

        if (!result.success()) {
            LOG.warnf("Failed to poll %s for event source %s: %s",
                    repository, eventSourceId, result.errorMessage());
            appendError(errors, repository + ": " + result.errorMessage());
            return 0;
        }

        if (result.notModified()) {
            LOG.debugf("No changes for %s (304 Not Modified)", repository);
            return 0;
        }

        JsonNode events = result.events();
        if (events == null || !events.isArray()) return 0;

        List<String> pageIds = new ArrayList<>();
        for (JsonNode event : events) {
            String id = event.path("id").asString(null);
            if (id != null) pageIds.add(id);
        }
        Set<String> alreadyStored = eventStreamService.existingSourceEventIds(eventSourceId, pageIds);

        int ingested = 0;
        boolean complete = true;

        // Events API returns newest first; process in reverse for chronological order
        for (int i = events.size() - 1; i >= 0; i--) {
            JsonNode event = events.get(i);
            String eventId = event.path("id").asString(null);
            if (eventId != null && alreadyStored.contains(eventId)) continue;

            try {
                JsonNode fullPr = normalizer.isSupportedPullRequestEvent(event)
                        ? backfillPr(apiBaseUrl, owner, repo, event, token)
                        : null;
                NormalizedEvent normalized = normalizer.normalize(event, eventSourceId, htmlBaseUrl, fullPr);
                if (normalized != null) {
                    PersistOutcome outcome = eventStreamService.persistEvent(normalized);
                    tally.record(outcome);
                    if (outcome.persisted()) {
                        ingested++;
                    }
                }
            } catch (RuntimeException e) {
                LOG.warnf(e, "Failed to ingest GitHub event %s from %s for event source %s; "
                        + "will retry on the next poll", eventId, repository, eventSourceId);
                appendError(errors, repository + ": failed to ingest event " + eventId + ": " + e.getMessage());
                complete = false;
                break;
            }
        }

        if (complete && result.etag() != null) {
            etagCache.put(cacheKey, result.etag());
        }

        LOG.debugf("Polled %s: %d events, %d already stored, %d ingested",
                repository, events.size(), alreadyStored.size(), ingested);
        return ingested;
    }

    private static void appendError(StringBuilder errors, String message) {
        if (!errors.isEmpty()) errors.append("; ");
        errors.append(message);
    }

    private JsonNode backfillPr(String apiBaseUrl, String owner, String repo,
                                 JsonNode event, String token) {
        JsonNode payload = event.path("payload");
        JsonNode prNode = payload.path("pull_request");
        int number = prNode.path("number").asInt(0);
        if (number == 0) return null;

        var result = apiClient.fetchPullRequest(apiBaseUrl, owner, repo, number, token);
        if (result.success()) {
            return result.data();
        }
        LOG.warnf("Failed to backfill PR #%d for %s/%s: %s", number, owner, repo, result.errorMessage());
        return null;
    }

    /**
     * Resolves the GitHub token. When the event source names a {@code secretName}, that secret must
     * exist. Otherwise the {@code GH_TOKEN} then {@code GITHUB_TOKEN} secrets are used, then the
     * environment variables of the same names. Expired secrets are never used.
     *
     * @param eventSource the event source
     * @return the token, or {@code null} when none is configured (anonymous polling)
     * @throws MissingSecretException when the configured secret does not exist, or the secret used has
     *                                expired or cannot be decrypted
     */
    String resolveToken(EventSourceEntity eventSource) {
        // An explicitly configured secret must exist; the fallback chain applies only when none is set.
        if (eventSource.secretName != null && !eventSource.secretName.isBlank()) {
            String token = environmentResolver.resolveSecretIfPresent(eventSource.secretName);
            if (token == null) {
                throw new MissingSecretException("Secret '" + eventSource.secretName + "' does not exist");
            }
            return token;
        }
        for (String defaultName : List.of("GH_TOKEN", "GITHUB_TOKEN")) {
            String token = environmentResolver.resolveSecretIfPresent(defaultName);
            if (token != null) {
                return token;
            }
        }
        String envToken = System.getenv("GH_TOKEN");
        return envToken != null ? envToken : System.getenv("GITHUB_TOKEN");
    }

    @Transactional
    void recordPollLog(String eventSourceId, String status, String message,
                        String detail, int eventsIngested, long durationMs) {
        EventSourcePollLogEntity log = new EventSourcePollLogEntity();
        log.eventSourceId = eventSourceId;
        log.status = status;
        log.message = message;
        log.detail = detail;
        log.eventsIngested = eventsIngested;
        log.durationMs = durationMs;
        log.createdOn = Instant.now();
        log.persist();
    }

    @Transactional
    void updateLastPolledAt(String eventSourceId) {
        EventSourceEntity eventSource = EventSourceEntity.findById(eventSourceId);
        if (eventSource != null) {
            eventSource.lastPolledAt = Instant.now();
        }
    }
}
