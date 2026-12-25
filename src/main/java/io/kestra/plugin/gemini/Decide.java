package io.kestra.plugin.gemini;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Metric;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.executions.metrics.Counter;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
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
@Schema(
    title = "Answer typed questions with Gemini Decision",
    description = """
        Sends an input and a map of typed questions to the [Decisions API](https://aistudio.google.com/docs/decisions-api) and returns one answer per question.
        Answers carry calibrated probabilities instead of generated text, so a flow can branch on them without parsing model output.
        `model` defaults to `gemini-decision-1` and also accepts `gemini-decision-2`, which is calibrated differently, so review your thresholds when you switch.
        The Decisions API is pre-GA (`v1beta`), so its request and response shape may change."""
)
@Plugin(
    examples = {
        @Example(
            title = "Route a support message to a team",
            full = true,
            code = """
                id: gemini_route_support_message
                namespace: company.team

                inputs:
                  - id: message
                    type: STRING
                    defaults: I was charged twice for my order.

                tasks:
                  - id: decide
                    type: io.kestra.plugin.gemini.Decide
                    apiKey: "{{ secret('GEMINI_API_KEY') }}"
                    input: "{{ inputs.message }}"
                    questions:
                      team:
                        type: CHOICE
                        instructions: Which team should handle this message?
                        criteria:
                          billing: Payments, invoices, and refunds
                          technical: Problems using the product
                          other: Anything else

                  - id: route
                    type: io.kestra.plugin.core.flow.Switch
                    value: "{{ outputs.decide.answers.team.choice }}"
                    cases:
                      billing:
                        - id: notify_billing
                          type: io.kestra.plugin.core.log.Log
                          message: Sent to billing
                      technical:
                        - id: notify_technical
                          type: io.kestra.plugin.core.log.Log
                          message: Sent to technical support
                    defaults:
                      - id: manual_review
                        type: io.kestra.plugin.core.log.Log
                        message: Needs a manual review
                """
        ),
        @Example(
            title = "Check an invoice PDF",
            full = true,
            code = """
                id: gemini_check_invoice
                namespace: company.team

                inputs:
                  - id: invoice
                    type: FILE

                tasks:
                  - id: decide
                    type: io.kestra.plugin.gemini.Decide
                    apiKey: "{{ secret('GEMINI_API_KEY') }}"
                    input: "{{ inputs.invoice }}"
                    mimeType: application/pdf
                    questions:
                      has_po_number:
                        type: NOUL
                        instructions: Does the invoice include a purchase order number?
                      legibility:
                        type: SCORE
                        instructions: How readable is the document?
                        criteria:
                          - Unreadable
                          - Partly readable
                          - Fully readable
                """
        )
    },
    metrics = {
        @Metric(
            name = "prompt.token.count",
            type = Counter.TYPE,
            description = "The number of tokens used in the input and questions."
        ),
        @Metric(
            name = "total.token.count",
            type = Counter.TYPE,
            description = "The total number of tokens processed by the Gemini model."
        )
    }
)
public class Decide extends AbstractGemini implements RunnableTask<Decide.Output> {

    private static final String DEFAULT_MODEL = "gemini-decision-1";
    private static final String DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com";
    private static final int MAX_FILE_BYTES = 100 * 1024 * 1024;
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson(false);

    @Schema(
        title = "Input to evaluate",
        description = "Text, or the Kestra storage URI of a file when `mimeType` is set."
    )
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> input;

    @Schema(
        title = "MIME type of the input file",
        description = """
            Set it to send `input` as a file read from Kestra storage, and leave it unset for text.
            Supports `application/pdf` and the `image/*`, `audio/*` and `video/*` types listed in the Decisions API guide.
            Files are sent inline and can be up to 100 MB. Google limits PDF files to 50 MB."""
    )
    @PluginProperty(group = "main")
    private Property<String> mimeType;

    @Schema(
        title = "Questions",
        description = """
            Typed questions keyed by a name you choose, and answers come back under the same names.
            Names may use letters, digits, `_` and `-`, up to 64 characters."""
    )
    @NotNull
    @PluginProperty(group = "main", additionalProperties = DecisionQuestion.class)
    private Property<Map<String, DecisionQuestion>> questions;

    @Schema(
        title = "Gemini API base URL",
        description = "Usually you don't need to change this. The API key is sent to this host."
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<String> baseUrl = Property.ofValue(DEFAULT_BASE_URL);

    // Runs after the parent constructor, so both the builder and YAML flows get the default of the inherited property.
    {
        if (model == null) {
            model = Property.ofValue(DEFAULT_MODEL);
        }
    }

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rModel = runContext.render(model).as(String.class).orElse(DEFAULT_MODEL);
        var rBaseUrl = runContext.render(baseUrl).as(String.class).orElse(DEFAULT_BASE_URL);
        var rQuestions = runContext.render(questions).asMap(String.class, DecisionQuestion.class);
        if (rQuestions.isEmpty()) {
            throw new IllegalArgumentException("Invalid 'questions': at least one question is required.");
        }

        var apiQuestions = new LinkedHashMap<String, Object>();
        rQuestions.forEach((name, question) -> apiQuestions.put(name, question.toApiMap(name)));

        var request = HttpRequest.builder()
            .method("POST")
            .uri(URI.create("%s/v1beta/decisions".formatted(StringUtils.removeEnd(rBaseUrl, "/"))))
            .addHeader("x-goog-api-key", renderApiKey(runContext))
            .addHeader("Accept", "application/json")
            .body(
                HttpRequest.StringRequestBody.builder()
                    .content(MAPPER.writeValueAsString(Map.of("model", rModel, "input", apiInput(runContext), "questions", apiQuestions)))
                    .contentType("application/json")
                    .charset(StandardCharsets.UTF_8)
                    .build()
            )
            .build();

        var configuration = HttpConfiguration.builder();
        if (resolveProxy(runContext).isPresent()) {
            configuration.proxy(proxy);
        }

        try (var client = new HttpClient(runContext, configuration.build())) {
            var result = parse(client.request(request, String.class).getBody());
            var missing = rQuestions.keySet().stream()
                .filter(name -> result.answers() == null || result.answers().get(name) == null)
                .collect(Collectors.joining(", "));
            if (!missing.isEmpty()) {
                throw new IllegalStateException("Gemini returned no answer for question(s): %s.".formatted(missing));
            }

            if (result.usage() != null) {
                runContext.metric(Counter.of("prompt.token.count", result.usage().inputTokens()));
                runContext.metric(Counter.of("total.token.count", result.usage().totalTokens()));
            }
            return Output.builder().answers(result.answers()).build();
        } catch (HttpClientResponseException e) {
            throw explain(e);
        }
    }

    private Object apiInput(RunContext runContext) throws IllegalVariableEvaluationException, IOException {
        var rInput = runContext.render(input).as(String.class).orElse("");
        if (rInput.isBlank()) {
            throw new IllegalArgumentException("Invalid 'input': it is empty. Set it to the text or file to evaluate.");
        }

        var rMimeType = runContext.render(mimeType).as(String.class).filter(StringUtils::isNotBlank).orElse(null);
        if (rMimeType == null) {
            // Without this check the model would silently judge the URI text instead of the file.
            if (rInput.startsWith("kestra://")) {
                throw new IllegalArgumentException("Invalid 'input': it is a Kestra storage URI. Set 'mimeType' to send the file.");
            }
            return rInput;
        }

        var blockType = blockType(rMimeType);
        try (var file = runContext.storage().getFile(URI.create(rInput))) {
            var bytes = file.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("Invalid 'input': the file is larger than the 100 MB the Decisions API accepts.");
            }
            return List.of(Map.of("type", blockType, "mime_type", rMimeType, "data", Base64.getEncoder().encodeToString(bytes)));
        }
    }

    private static String blockType(String rMimeType) {
        if ("application/pdf".equals(rMimeType)) {
            return "document";
        }
        var family = StringUtils.substringBefore(rMimeType, "/");
        if (List.of("image", "audio", "video").contains(family)) {
            return family;
        }
        throw new IllegalArgumentException("Unsupported 'mimeType' '%s'. Use application/pdf or an image, audio or video type.".formatted(rMimeType));
    }

    private static DecisionResponse parse(String body) {
        if (StringUtils.isBlank(body)) {
            throw new IllegalStateException("Gemini returned an empty response body. Retry the task.");
        }
        try {
            return MAPPER.readValue(body, DecisionResponse.class);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to parse the Decisions API response. The API is pre-GA and its response shape may have changed.", e);
        }
    }

    private static HttpClientResponseException explain(HttpClientResponseException e) {
        if (e.getResponse() == null || e.getResponse().getStatus() == null) {
            return e;
        }
        var status = e.getResponse().getStatus().getCode();
        var hint = switch (status) {
            case 401, 403 -> " Check that 'apiKey' is valid and allowed to use the Decisions API.";
            case 404 -> " Check 'model' and 'baseUrl'.";
            case 407 -> " Check proxy.username and proxy.password, and that the proxy accepts Basic authentication.";
            case 429 -> " The quota or rate limit is exceeded, wait or add a 'retry' to the task.";
            default -> "";
        };
        return new HttpClientResponseException("Decisions API request failed (HTTP %d): %s%s".formatted(status, apiMessage(e.getResponse().getBody()), hint), e.getResponse(), e);
    }

    private static String apiMessage(Object body) {
        var text = body instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(body);
        try {
            var message = MAPPER.readTree(text).path("error").path("message").asText();
            if (!message.isBlank()) {
                return message;
            }
        } catch (IOException ignored) {
            // Proxies and gateways answer with HTML or plain text.
        }
        return StringUtils.abbreviate(StringUtils.normalizeSpace(text), 500);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record DecisionResponse(Map<String, DecisionAnswer> answers, Usage usage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Usage(
        @JsonProperty("total_input_tokens") long inputTokens,
        @JsonProperty("total_tokens") long totalTokens) {
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Answers", description = "One answer per question, keyed by the names used in `questions`.")
        private final Map<String, DecisionAnswer> answers;
    }
}
