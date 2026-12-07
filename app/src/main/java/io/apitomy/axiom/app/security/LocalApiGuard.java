package io.apitomy.axiom.app.security;

import io.quarkus.vertx.http.runtime.filters.Filters;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Protects the local, unauthenticated Axiom HTTP server against malicious web pages open in the user's
 * browser. It runs as a Vert.x filter, so it covers every endpoint: the REST API, the SSE stream and the
 * static UI.
 * <ul>
 *     <li><b>Host check</b> (DNS rebinding): the Host header must name {@code localhost}, {@code 127.0.0.1},
 *     {@code [::1]} or a host listed in {@code axiom.security.allowed-hosts}. The port is not checked.
 *     Disable with {@code axiom.security.host-check.enabled=false}.</li>
 *     <li><b>Origin check</b> (CSRF): a state-changing request (POST, PUT, PATCH, DELETE) carrying an Origin
 *     header must come from the request's own host and port, from a loopback host on any port (the Vite
 *     dev server) or from an origin listed in {@code axiom.security.allowed-origins}.</li>
 *     <li><b>Client header</b> (CSRF): a state-changing request that looks browser-originated (it has an
 *     Origin header, or a Sec-Fetch-Site header other than {@code none}) must carry a non-empty
 *     {@value #CLIENT_HEADER} header. Browsers only send custom headers cross-origin after a CORS
 *     preflight, which Axiom never grants.</li>
 * </ul>
 * Non-browser clients (SDKs, curl, agents, webhooks) send neither Origin nor Sec-Fetch-Site and are only
 * subject to the Host check. Rejected requests get a {@code 403} with a plain-text explanation.
 */
@ApplicationScoped
public class LocalApiGuard {

    /** Header the Axiom UI sends with every state-changing request. */
    public static final String CLIENT_HEADER = "X-Axiom-Client";

    /** Runs before the other filters (e.g. CORS) and all routes. */
    private static final int PRIORITY = 1000;

    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    private static final Set<HttpMethod> STATE_CHANGING_METHODS =
            Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE);

    private static final Logger LOG = Logger.getLogger(LocalApiGuard.class);

    private final boolean hostCheckEnabled;
    private final Set<String> allowedHosts;
    private final Set<String> allowedOrigins;

    /**
     * Creates the guard.
     *
     * @param hostCheckEnabled whether the Host header is checked
     * @param allowedHosts     extra host names accepted in the Host header
     * @param allowedOrigins   extra origins (e.g. {@code https://tools.example.com}) accepted for
     *                         state-changing requests
     */
    public LocalApiGuard(
            @ConfigProperty(name = "axiom.security.host-check.enabled", defaultValue = "true")
            boolean hostCheckEnabled,
            @ConfigProperty(name = "axiom.security.allowed-hosts") Optional<List<String>> allowedHosts,
            @ConfigProperty(name = "axiom.security.allowed-origins") Optional<List<String>> allowedOrigins) {
        this.hostCheckEnabled = hostCheckEnabled;
        this.allowedHosts = normalize(allowedHosts);
        this.allowedOrigins = normalize(allowedOrigins).stream()
                .map(o -> o.endsWith("/") ? o.substring(0, o.length() - 1) : o)
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Registers the guard as a Vert.x HTTP filter.
     *
     * @param filters the Quarkus HTTP filters
     */
    void register(@Observes Filters filters) {
        filters.register(this::handle, PRIORITY);
    }

    /**
     * Checks one request and either rejects it with {@code 403} or passes it on.
     *
     * @param ctx the routing context
     */
    void handle(RoutingContext ctx) {
        String rejection = check(ctx.request());
        if (rejection == null) {
            ctx.next();
            return;
        }
        LOG.warnf("Rejected %s %s: %s", ctx.request().method(), ctx.request().path(), rejection);
        ctx.response().setStatusCode(403)
                .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
                .end("Forbidden: " + rejection);
    }

    /**
     * Returns why the request must be rejected, or {@code null} when it is allowed.
     */
    private String check(HttpServerRequest request) {
        String host = request.getHeader(HttpHeaders.HOST);
        HostPort requestHost = HostPort.parse(host);
        if (hostCheckEnabled && (requestHost == null || !isAllowedHost(requestHost.host()))) {
            return "the Host header '" + host + "' is not allowed. Add the host name to "
                    + "axiom.security.allowed-hosts to accept it.";
        }
        if (!STATE_CHANGING_METHODS.contains(request.method())) {
            return null;
        }
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && !isAllowedOrigin(origin, requestHost)) {
            return "cross-origin request from Origin '" + origin + "' is not allowed. Add the origin to "
                    + "axiom.security.allowed-origins to accept it.";
        }
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        boolean browserOriginated = origin != null
                || (fetchSite != null && !"none".equalsIgnoreCase(fetchSite.trim()));
        if (browserOriginated) {
            String client = request.getHeader(CLIENT_HEADER);
            if (client == null || client.isBlank()) {
                return "browser requests that change state must send the " + CLIENT_HEADER + " header.";
            }
        }
        return null;
    }

    private boolean isAllowedHost(String hostName) {
        return LOOPBACK_HOSTS.contains(hostName) || allowedHosts.contains(hostName);
    }

    private boolean isAllowedOrigin(String origin, HostPort requestHost) {
        String normalized = origin.trim().toLowerCase(Locale.ROOT);
        if (allowedOrigins.contains(normalized)) {
            return true;
        }
        URI uri;
        try {
            uri = new URI(normalized);
        } catch (URISyntaxException e) {
            return false;
        }
        if (uri.getHost() == null || uri.getScheme() == null) {
            return false; // e.g. the opaque "null" origin
        }
        String originHost = uri.getHost().contains(":") && !uri.getHost().startsWith("[")
                ? "[" + uri.getHost() + "]" : uri.getHost();
        if (LOOPBACK_HOSTS.contains(originHost)) {
            return true;
        }
        if (requestHost == null || !originHost.equals(requestHost.host())) {
            return false;
        }
        if (uri.getPort() == requestHost.port()) {
            return true;
        }
        // An omitted port stands for the scheme's default port on either side.
        int originPort = uri.getPort() != -1 ? uri.getPort() : defaultPort(uri.getScheme());
        return requestHost.port() == -1 ? originPort == 80 || originPort == 443
                : originPort == requestHost.port();
    }

    private static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    private static Set<String> normalize(Optional<List<String>> values) {
        return values.orElse(List.of()).stream()
                .map(v -> v.trim().toLowerCase(Locale.ROOT))
                .filter(v -> !v.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * A host name (lower case, IPv6 addresses in brackets) and port ({@code -1} when absent) taken from a
     * Host header.
     *
     * @param host the host name
     * @param port the port, or {@code -1}
     */
    record HostPort(String host, int port) {

        /**
         * Parses a Host header value.
         *
         * @param value the header value
         * @return the host and port, or {@code null} when the value is missing or malformed
         */
        static HostPort parse(String value) {
            if (value == null || value.isBlank()) {
                return null;
            }
            String v = value.trim().toLowerCase(Locale.ROOT);
            String host;
            String portPart;
            if (v.startsWith("[")) {
                int end = v.indexOf(']');
                if (end < 0) {
                    return null;
                }
                host = v.substring(0, end + 1);
                String rest = v.substring(end + 1);
                if (!rest.isEmpty() && !rest.startsWith(":")) {
                    return null;
                }
                portPart = rest.isEmpty() ? null : rest.substring(1);
            } else {
                int colon = v.indexOf(':');
                if (colon != v.lastIndexOf(':')) {
                    return null;
                }
                host = colon < 0 ? v : v.substring(0, colon);
                portPart = colon < 0 ? null : v.substring(colon + 1);
            }
            if (host.isEmpty() || host.equals("[]")) {
                return null;
            }
            if (portPart == null) {
                return new HostPort(host, -1);
            }
            try {
                int port = Integer.parseInt(portPart);
                return port >= 0 && port <= 65535 ? new HostPort(host, port) : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
