package io.kestra.plugin.gemini;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.api.client.http.GenericUrl;
import com.google.api.client.http.HttpResponseException;
import com.google.genai.types.HttpOptions;
import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class ProxySupportTest {
    private static final String USER = "proxy-user";
    private static final String PASSWORD = "proxy-pass";
    private static final String EXPECTED_AUTH = "Basic " + Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    private static final String BODY = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Georgia\"}]}}]}";

    @Inject
    private RunContextFactory runContextFactory;

    private HttpServer proxyServer;
    private final List<String> seenAuthHeaders = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startProxy() throws Exception {
        proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxyServer.createContext("/", exchange ->
        {
            var auth = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            seenAuthHeaders.add(auth == null ? "none" : auth);
            exchange.getRequestBody().readAllBytes();
            if (!EXPECTED_AUTH.equals(auth)) {
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"test\"");
                exchange.sendResponseHeaders(407, -1);
            } else {
                var bytes = BODY.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        proxyServer.start();
    }

    @AfterEach
    void stopProxy() {
        proxyServer.stop(0);
    }

    private int proxyPort() {
        return proxyServer.getAddress().getPort();
    }

    private TextCompletion task(ProxyConfiguration proxy) {
        return TextCompletion.builder()
            .id(IdUtils.create())
            .type(TextCompletion.class.getName())
            .apiKey(Property.ofValue("key"))
            .model(Property.ofValue("gemini-test"))
            .prompt(Property.ofValue("hi"))
            .proxy(proxy)
            .build();
    }

    private ProxyConfiguration httpProxy(String username, String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(proxyPort()))
            .username(username == null ? null : Property.ofValue(username))
            .password(password == null ? null : Property.ofValue(password))
            .build();
    }

    @Test
    void apiKeyCallGoesThroughAuthenticatedProxy() throws Exception {
        var runContext = runContextFactory.of();
        var options = task(httpProxy(USER, PASSWORD)).proxyOptions(runContext);

        try (var client = AbstractGemini.buildClient("key", options, Optional.of(HttpOptions.builder().baseUrl("http://gemini.test").build()))) {
            var response = client.models.generateContent("gemini-test", "hi", null);
            assertThat(response.text(), is("Georgia"));
        }

        assertThat(seenAuthHeaders, contains("none", EXPECTED_AUTH));
    }

    @Test
    void wrongPasswordSurfacesActionableError() throws Exception {
        var task = task(httpProxy(USER, "wrong-pass"));
        var options = task.proxyOptions(runContextFactory.of());

        var thrown = assertThrows(RuntimeException.class, () -> {
            try (var client = AbstractGemini.buildClient("key", options, Optional.of(HttpOptions.builder().baseUrl("http://gemini.test").build()))) {
                client.models.generateContent("gemini-test", "hi", null);
            }
        });

        var translated = task.translateProxyFailure(thrown);
        assertThat(translated, instanceOf(IllegalStateException.class));
        assertThat(translated.getMessage(), containsString("proxy.username"));
        assertThat(translated.getMessage(), containsString("proxy.password"));
        assertThat(translated.getMessage().contains("wrong-pass"), is(false));
        // SDK retries are bounded: the call must give up instead of looping on 407.
        assertThat(seenAuthHeaders.size(), lessThanOrEqualTo(10));
    }

    @Test
    void noProxyWhenAddressBlankOrAbsent() throws Exception {
        var runContext = runContextFactory.of();
        assertThat(task(null).proxyOptions(runContext).isPresent(), is(false));
        var blank = ProxyConfiguration.builder().address(Property.ofValue("  ")).build();
        assertThat(task(blank).proxyOptions(runContext).isPresent(), is(false));
    }

    @Test
    void addressWithoutPort() {
        var proxy = ProxyConfiguration.builder().type(Property.ofValue(Proxy.Type.HTTP)).address(Property.ofValue("h")).build();
        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).proxyOptions(runContextFactory.of()));
        assertThat(e.getMessage(), containsString("proxy.port"));
    }

    @Test
    void directTypeWithAddress() {
        var proxy = ProxyConfiguration.builder().address(Property.ofValue("h")).port(Property.ofValue(1)).build();
        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).proxyOptions(runContextFactory.of()));
        assertThat(e.getMessage(), containsString("proxy.type"));
    }

    @Test
    void usernameWithoutPassword() {
        var e = assertThrows(IllegalArgumentException.class, () -> task(httpProxy(USER, null)).proxyOptions(runContextFactory.of()));
        assertThat(e.getMessage(), containsString("proxy.username"));
        assertThat(e.getMessage().contains(USER), is(false));
    }

    @Test
    void credentialsWithSocks() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.SOCKS))
            .address(Property.ofValue("h"))
            .port(Property.ofValue(1))
            .username(Property.ofValue(USER))
            .password(Property.ofValue(PASSWORD))
            .build();
        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).proxyOptions(runContextFactory.of()));
        assertThat(e.getMessage(), containsString("SOCKS"));
    }

    @Test
    void oauthTransportAuthenticatesToProxy() throws Exception {
        var resolved = task(httpProxy(USER, PASSWORD)).resolveProxy(runContextFactory.of()).orElseThrow();
        try (var factory = AbstractGemini.proxiedTransportFactory(resolved)) {
            var transport = factory.create();
            assertThat(factory.create() == transport, is(true));

            var response = transport.createRequestFactory()
                .buildGetRequest(new GenericUrl("http://oauth.test/token"))
                .execute();

            assertThat(response.parseAsString(), is(BODY));
            assertThat(seenAuthHeaders, contains("none", EXPECTED_AUTH));
        }
    }

    @Test
    void oauthTransportWrongPasswordIsTranslated() throws Exception {
        var task = task(httpProxy(USER, "wrong-pass"));
        var resolved = task.resolveProxy(runContextFactory.of()).orElseThrow();
        try (var factory = AbstractGemini.proxiedTransportFactory(resolved)) {
            var request = factory.create().createRequestFactory()
                .buildGetRequest(new GenericUrl("http://oauth.test/token"));
            var httpFailure = assertThrows(HttpResponseException.class, request::execute);
            assertThat(httpFailure.getStatusCode(), is(407));

            // Vertex mode wraps the token failure; the cause-chain walk must still find the 407.
            var translated = task.translateProxyFailure(new IllegalStateException("Failed to get credentials", httpFailure));
            assertThat(translated, instanceOf(IllegalStateException.class));
            assertThat(translated.getMessage(), containsString("proxy.username"));
            assertThat(translated.getMessage(), containsString("proxy.password"));
            assertThat(translated.getMessage().contains("wrong-pass"), is(false));
            assertThat(translated.getCause().getCause(), is(httpFailure));
        }
    }

    @Test
    void routePlannerBypassesMetadataServer() throws Exception {
        var proxyHost = new HttpHost("127.0.0.1", proxyPort());
        var planner = new AbstractGemini.MetadataBypassRoutePlanner(proxyHost);

        assertThat(planner.determineProxy(new HttpHost("http", "169.254.169.254", 80), null), nullValue());
        assertThat(planner.determineProxy(new HttpHost("http", "metadata.google.internal", 80), null), nullValue());
        assertThat(planner.determineProxy(new HttpHost("https", "oauth2.googleapis.com", 443), null), is(proxyHost));
    }
}
