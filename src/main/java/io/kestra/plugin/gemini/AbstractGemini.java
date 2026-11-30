package io.kestra.plugin.gemini;

import java.io.Closeable;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.routing.DefaultRoutePlanner;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.protocol.HttpContext;

import com.google.api.client.http.HttpResponseException;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.apache.v5.Apache5HttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.auth.http.HttpTransportFactory;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.Client;
import com.google.genai.errors.ApiException;
import com.google.genai.types.*;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.executions.metrics.Counter;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractGemini extends Task {

    @Schema(
        title = "Gemini API key",
        description = "Secret used for direct Gemini API calls; render from a secure variable."
    )
    @NotNull
    @PluginProperty(group = "main", secret = true)
    protected Property<String> apiKey;

    @Schema(
        title = "Generative model",
        description = "Gemini model identifier to call (e.g., `gemini-3.8-flash`, `gemini-3.5-flash-lite`). Must support the requested input type."
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<String> model;

    @Schema(
        title = "Proxy configuration",
        description = """
            Optional proxy used for every call to Gemini (and to Google OAuth in Vertex AI mode).
            `type` defaults to `DIRECT`, so set `type: HTTP` (or `SOCKS`) together with `address` and `port`.
            `username` and `password` enable Basic proxy authentication and are only supported with `type: HTTP`.
            When unset or when `address` is blank, no proxy is configured and the JVM defaults apply."""
    )
    @PluginProperty(group = "connection")
    protected ProxyConfiguration proxy;

    private static final String CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform";
    private static final Set<String> METADATA_SERVER_HOSTS = Set.of("169.254.169.254", "metadata.google.internal");

    protected record ResolvedProxy(Proxy.Type type, String host, int port, String username, String password) {
        boolean hasCredentials() {
            return username != null;
        }

        @Override
        public String toString() {
            return type + "://" + host + ":" + port;
        }
    }

    protected Optional<ResolvedProxy> resolveProxy(RunContext runContext) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return Optional.empty();
        }

        var rAddress = runContext.render(proxy.getAddress()).as(String.class).orElse(null);
        if (StringUtils.isBlank(rAddress)) {
            return Optional.empty();
        }

        var rPort = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set"));
        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (rType == Proxy.Type.DIRECT) {
            throw new IllegalArgumentException("proxy.type must be HTTP or SOCKS when proxy.address is set (it defaults to DIRECT)");
        }

        var rUsername = runContext.render(proxy.getUsername()).as(String.class).filter(StringUtils::isNotEmpty).orElse(null);
        var rPassword = runContext.render(proxy.getPassword()).as(String.class).filter(StringUtils::isNotEmpty).orElse(null);
        if ((rUsername == null) != (rPassword == null)) {
            throw new IllegalArgumentException("proxy.username and proxy.password must be set together");
        }
        if (rUsername != null && rType == Proxy.Type.SOCKS) {
            throw new IllegalArgumentException("proxy.username and proxy.password are not supported with proxy.type SOCKS, use type HTTP");
        }

        return Optional.of(new ResolvedProxy(rType, rAddress.trim(), rPort, rUsername, rPassword));
    }

    protected Optional<ProxyOptions> proxyOptions(RunContext runContext) throws IllegalVariableEvaluationException {
        return resolveProxy(runContext).map(AbstractGemini::toProxyOptions);
    }

    protected static ProxyOptions toProxyOptions(ResolvedProxy resolved) {
        var builder = ProxyOptions.builder()
            .type(resolved.type() == Proxy.Type.SOCKS ? ProxyType.Known.SOCKS : ProxyType.Known.HTTP)
            .host(resolved.host())
            .port(resolved.port());
        if (resolved.hasCredentials()) {
            builder.username(resolved.username()).password(resolved.password());
        }
        return builder.build();
    }

    protected Client client(RunContext runContext) throws IllegalVariableEvaluationException {
        var rApiKey = renderApiKey(runContext);
        return buildClient(rApiKey, proxyOptions(runContext), Optional.empty());
    }

    protected String renderApiKey(RunContext runContext) throws IllegalVariableEvaluationException {
        return runContext.render(apiKey).as(String.class)
            .orElseThrow(() -> new IllegalArgumentException("apiKey is required"));
    }

    // Turns a proxy 407 failure into an actionable error (no credentials in the message); others are returned unchanged.
    protected RuntimeException translateProxyFailure(RuntimeException e) {
        if (proxy == null) {
            return e;
        }
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            // Proxy 407: ApiException (plain HTTP), HttpResponseException (Vertex OAuth via Apache5) or OkHttp CONNECT failure.
            var proxyAuthFailed = (t instanceof ApiException api && api.code() == 407)
                || (t instanceof HttpResponseException hre && hre.getStatusCode() == 407)
                || (t.getMessage() != null && t.getMessage().contains("Failed to authenticate with proxy"));
            if (proxyAuthFailed) {
                return new IllegalStateException(
                    "The proxy rejected the credentials (HTTP 407). Check proxy.username and proxy.password, and that the proxy accepts Basic authentication.",
                    e
                );
            }
        }
        return e;
    }

    static Client buildClient(String rApiKey, Optional<ProxyOptions> proxyOptions, Optional<HttpOptions> httpOptions) {
        var builder = Client.builder().apiKey(rApiKey);
        proxyOptions.ifPresent(options -> builder.clientOptions(ClientOptions.builder().proxyOptions(options).build()));
        httpOptions.ifPresent(builder::httpOptions);
        return builder.build();
    }

    protected static GoogleCredentials proxiedApplicationDefaultCredentials(ProxiedTransportFactory transportFactory) {
        try {
            return GoogleCredentials.getApplicationDefault(transportFactory)
                .createScoped(CLOUD_PLATFORM_SCOPE);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to get application default credentials for Vertex AI: " + e.getMessage(), e);
        }
    }

    static ProxiedTransportFactory proxiedTransportFactory(ResolvedProxy resolved) {
        return new ProxiedTransportFactory(resolved);
    }

    // google-auth calls create() on every token refresh; sharing one transport per run avoids leaking connection pools.
    static final class ProxiedTransportFactory implements HttpTransportFactory, Closeable {
        private final ResolvedProxy resolved;
        private HttpTransport transport;

        ProxiedTransportFactory(ResolvedProxy resolved) {
            this.resolved = resolved;
        }

        @Override
        public synchronized HttpTransport create() {
            if (transport == null) {
                transport = resolved.type() == Proxy.Type.SOCKS ? socksTransport() : httpTransport();
            }
            return transport;
        }

        // The JDK connection factory handles SOCKS natively, whereas the Apache transport can only talk HTTP proxies.
        private HttpTransport socksTransport() {
            var socksProxy = new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(resolved.host(), resolved.port()));
            return new NetHttpTransport.Builder()
                .setConnectionFactory(url -> openConnection(url, socksProxy))
                .build();
        }

        static HttpURLConnection openConnection(URL url, Proxy socksProxy) throws IOException {
            return (HttpURLConnection) url.openConnection(METADATA_SERVER_HOSTS.contains(url.getHost()) ? Proxy.NO_PROXY : socksProxy);
        }

        private HttpTransport httpTransport() {
            var proxyHost = new HttpHost(resolved.host(), resolved.port());
            var clientBuilder = Apache5HttpTransport.newDefaultHttpClientBuilder()
                .setRoutePlanner(new MetadataBypassRoutePlanner(proxyHost));
            if (resolved.hasCredentials()) {
                var provider = new BasicCredentialsProvider();
                provider.setCredentials(
                    new AuthScope(resolved.host(), resolved.port()),
                    new UsernamePasswordCredentials(resolved.username(), resolved.password().toCharArray())
                );
                clientBuilder.setDefaultCredentialsProvider(provider);
            }
            return new Apache5HttpTransport(clientBuilder.build());
        }

        @Override
        public synchronized void close() throws IOException {
            if (transport != null) {
                transport.shutdown(); // no-op for NetHttpTransport
                transport = null;
            }
        }
    }

    // ADC reads tokens from the GCE/GKE metadata server, which is only reachable directly.
    static final class MetadataBypassRoutePlanner extends DefaultRoutePlanner {
        private final HttpHost proxyHost;

        MetadataBypassRoutePlanner(HttpHost proxyHost) {
            super(null);
            this.proxyHost = proxyHost;
        }

        @Override
        protected HttpHost determineProxy(HttpHost target, HttpContext context) throws HttpException {
            return METADATA_SERVER_HOSTS.contains(target.getHostName()) ? null : proxyHost;
        }
    }

    protected void sendMetrics(RunContext runContext, List<GenerateContentResponseUsageMetadata> metadata) {
        runContext.metric(Counter.of("candidate.token.count", metadata.stream().mapToInt(m -> m.candidatesTokenCount().orElse(0)).sum()));
        runContext.metric(Counter.of("prompt.token.count", metadata.stream().mapToInt(m -> m.promptTokenCount().orElse(0)).sum()));
        runContext.metric(Counter.of("total.token.count", metadata.stream().mapToInt(m -> m.totalTokenCount().orElse(0)).sum()));
    }

    public record Prediction(Optional<List<SafetyRating>> safetyRatings, CitationMetadata citationMetadata,
        String content) {
        public static Prediction of(Candidate candidate) {
            return new Prediction(
                candidate.safetyRatings(),
                candidate.citationMetadata().orElse(null),
                candidate.content().map(Content::text).orElse("")
            );
        }
    }
}
