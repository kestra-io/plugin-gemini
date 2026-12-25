package io.kestra.plugin.gemini;

import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.junit.annotations.LoadFlows;
import io.kestra.core.models.flows.State;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.runners.TestRunnerUtils;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.utils.IdUtils;

import jakarta.inject.Inject;

import static io.kestra.core.tenant.TenantService.MAIN_TENANT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest(startRunner = true)
class DecideTest {
    private static final String API_KEY = "test-key";
    private static final DecisionQuestion DAMAGED = DecisionQuestion.builder()
        .type(DecisionType.NOUL)
        .instructions("Did the item arrive damaged?")
        .build();
    private static final String DAMAGED_RESPONSE = """
        {"answers": {"damaged": {"type": "noul", "noul": 0.98, "confidence": 0.98, "future_field": 1}}, "usage": {"total_input_tokens": 100, "total_output_tokens": 0, "total_tokens": 100}}""";

    private record Received(URI uri, String apiKey, JsonNode body) {
    }

    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    private TestRunnerUtils runnerUtils;

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile String response = DAMAGED_RESPONSE;
    private HttpServer server;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange ->
        {
            var body = JacksonMapper.ofJson().readTree(exchange.getRequestBody().readAllBytes());
            received.add(new Received(exchange.getRequestURI(), exchange.getRequestHeaders().getFirst("x-goog-api-key"), body));
            var bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void shouldAnswerEveryQuestionType() throws Exception {
        response = """
            {
              "answers": {
                "damaged": {"type": "noul", "noul": 0.98, "confidence": 0.98},
                "team": {"type": "choice", "choice": "billing", "probabilities": {"billing": 0.9, "other": 0.1}, "confidence": 0.9},
                "severity": {"type": "score", "score": 1.12, "legend": {"0": "Low", "1": "High"}, "probabilities": {"0": 0.1, "1": 0.9}, "confidence": 0.73}
              },
              "usage": {"total_input_tokens": 324, "total_output_tokens": 0, "total_tokens": 324}
            }""";
        var runContext = runContextFactory.of(Map.of("message", "The mug is cracked", "item", "mug"));
        var damaged = DecisionQuestion.builder()
            .type(DecisionType.NOUL)
            .instructions("Is the {{ item }} damaged?")
            .criteria(Map.of("true_description", "Broken", "false_description", "Intact"))
            .build();
        var team = DecisionQuestion.builder().type(DecisionType.CHOICE).instructions("Which team?").criteria(List.of("billing", "other")).build();
        var severity = DecisionQuestion.builder().type(DecisionType.SCORE).instructions("How severe?").criteria(List.of("Low", "High")).build();

        var output = task(Map.of("team", team))
            .questions(Property.ofExpression(JacksonMapper.ofJson().writeValueAsString(Map.of("damaged", damaged, "team", team, "severity", severity))))
            .input(Property.ofExpression("{{ message }}"))
            .model(Property.ofValue("gemini-decision-2"))
            .build()
            .run(runContext);

        assertThat(output.getAnswers().get("damaged").getNoul(), is(0.98));
        assertThat(output.getAnswers().get("team").getChoice(), is("billing"));
        assertThat(output.getAnswers().get("team").getProbabilities(), is(Map.of("billing", 0.9, "other", 0.1)));
        assertThat(output.getAnswers().get("severity").getScore(), is(1.12));
        assertThat(output.getAnswers().get("severity").getLegend().get("1"), is("High"));
        assertThat(output.getAnswers().get("severity").getConfidence(), is(0.73));
        assertThat(runContext.metrics().stream().filter(m -> m.getName().equals("prompt.token.count")).findFirst().orElseThrow().getValue(), is(324.0));

        assertThat(received, hasSize(1));
        assertThat(received.getFirst().uri().getPath(), is("/v1beta/decisions"));
        assertThat(received.getFirst().apiKey(), is(API_KEY));
        assertThat(received.getFirst().body(), is(JacksonMapper.ofJson().readTree("""
            {
              "model": "gemini-decision-2",
              "input": "The mug is cracked",
              "questions": {
                "damaged": {"type": "noul", "instructions": "Is the mug damaged?", "criteria": {"true_description": "Broken", "false_description": "Intact"}},
                "team": {"type": "choice", "instructions": "Which team?", "criteria": {"billing": "", "other": ""}},
                "severity": {"type": "score", "instructions": "How severe?", "criteria": ["Low", "High"]}
              }
            }""")));
    }

    @Test
    void shouldSendPdfFromStorageAsDocument() throws Exception {
        assertFileIsSentAs("application/pdf", "document");
    }

    @Test
    void shouldSendImageFromStorageAsImage() throws Exception {
        assertFileIsSentAs("image/png", "image");
    }

    private void assertFileIsSentAs(String mimeType, String blockType) throws Exception {
        var runContext = runContextFactory.of();
        var content = "file content".getBytes(StandardCharsets.UTF_8);
        var uri = runContext.storage().putFile(new ByteArrayInputStream(content), IdUtils.create());

        task(Map.of("damaged", DAMAGED)).input(Property.ofValue(uri.toString())).mimeType(Property.ofValue(mimeType)).build().run(runContext);

        var block = received.getFirst().body().path("input").path(0);
        assertThat(block.path("type").asText(), is(blockType));
        assertThat(block.path("mime_type").asText(), is(mimeType));
        assertThat(Base64.getDecoder().decode(block.path("data").asText()), is(content));
    }

    @Test
    void shouldFailWithTheApiMessage() {
        assertApiErrorMessage(400, "Request blocked due to safety violations", "HTTP 400");
    }

    @Test
    void shouldExplainAnExceededQuota() {
        assertApiErrorMessage(429, "Resource exhausted", "quota or rate limit");
    }

    private void assertApiErrorMessage(int code, String message, String expected) {
        status = code;
        response = """
            {"error": {"code": "error", "message": "%s"}}""".formatted(message);

        var exception = assertThrows(HttpClientResponseException.class, () -> task(Map.of("damaged", DAMAGED)).build().run(runContextFactory.of()));

        assertThat(exception.getMessage(), allOf(containsString(message), containsString(expected), not(containsString(API_KEY))));
    }

    @Test
    void shouldFailWhenAnAnswerIsMissing() {
        response = "{\"answers\": {}}";

        var exception = assertThrows(IllegalStateException.class, () -> task(Map.of("damaged", DAMAGED)).build().run(runContextFactory.of()));

        assertThat(exception.getMessage(), containsString("damaged"));
    }

    @Test
    void shouldRejectInvalidPropertiesBeforeCallingTheApi() {
        var noCriteria = DecisionQuestion.builder().type(DecisionType.CHOICE).instructions("Which team?").build();
        var badQuestion = task(Map.of("team", noCriteria)).build();
        var fileWithoutMimeType = task(Map.of("damaged", DAMAGED)).input(Property.ofValue("kestra:///file.pdf")).build();
        var badMimeType = task(Map.of("damaged", DAMAGED)).mimeType(Property.ofValue("application/zip")).build();

        assertThat(assertThrows(IllegalArgumentException.class, () -> badQuestion.run(runContextFactory.of())).getMessage(), containsString("'criteria' of a CHOICE question"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> fileWithoutMimeType.run(runContextFactory.of())).getMessage(), containsString("Set 'mimeType'"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> badMimeType.run(runContextFactory.of())).getMessage(), containsString("application/zip"));
        assertThat(received, is(empty()));
    }

    @Test
    void shouldCallGeminiThroughTheProxy() throws Exception {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(server.getAddress().getPort()))
            .build();

        task(Map.of("damaged", DAMAGED)).baseUrl(Property.ofValue("http://gemini.invalid")).proxy(proxy).build().run(runContextFactory.of());

        assertThat(received.getFirst().uri().toString(), containsString("/v1beta/decisions"));
    }

    @Test
    @LoadFlows("flows/decide.yaml")
    void shouldRouteOnAChoiceWithTheDefaultModel() throws Exception {
        response = """
            {"answers": {"team": {"type": "choice", "choice": "billing", "probabilities": {"billing": 0.9, "technical": 0.1}, "confidence": 0.9}}}""";

        var execution = runnerUtils.runOne(MAIN_TENANT, "io.kestra.tests", "decide", null, (flow, e) -> Map.of("baseUrl", baseUrl()));

        assertThat(execution.getState().getCurrent(), is(State.Type.SUCCESS));
        assertThat(execution.findTaskRunsByTaskId("notify_billing"), hasSize(1));
        assertThat(received.getFirst().body().path("model").asText(), is("gemini-decision-1"));
        assertThat(received.getFirst().body().at("/questions/team/criteria/technical").asText("dropped"), is(""));
    }

    private String baseUrl() {
        return "http://127.0.0.1:%d".formatted(server.getAddress().getPort());
    }

    private Decide.DecideBuilder<?, ?> task(Map<String, DecisionQuestion> questions) {
        return Decide.builder()
            .id(IdUtils.create())
            .type(Decide.class.getName())
            .apiKey(Property.ofValue(API_KEY))
            .baseUrl(Property.ofValue(baseUrl()))
            .input(Property.ofValue("The blue mug arrived cracked."))
            .questions(Property.ofValue(questions));
    }
}
