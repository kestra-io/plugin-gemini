package io.kestra.plugin.gemini;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Builder
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Schema(
    title = "Question",
    description = "A typed question evaluated against the input."
)
public class DecisionQuestion {

    @Schema(
        title = "Question type",
        description = "`NOUL` (yes/no), `CHOICE` (pick one option) or `SCORE` (rate along ordered rubric levels)."
    )
    private DecisionType type;

    @Schema(
        title = "Instructions",
        description = "The full question to answer. The model never sees the question name."
    )
    private String instructions;

    @Schema(
        title = "Criteria",
        description = """
            Depends on the question type.
            `CHOICE` requires a map of option name to description, or a list of option names when none needs a description.
            In a map, use an empty string for an option without a description, because Kestra drops entries whose value is null.
            `SCORE` requires a list of level descriptions, lowest first.
            `NOUL` optionally takes a map with the keys `true_description` and `false_description`.""",
        anyOf = { Map.class, List.class }
    )
    private Object criteria;

    Map<String, Object> toApiMap(String name) {
        if (type == null) {
            throw invalid(name, "'type' is missing, set it to one of: NOUL, CHOICE, SCORE");
        }
        if (StringUtils.isBlank(instructions)) {
            throw invalid(name, "'instructions' is missing or empty, set it to the question the model should answer");
        }

        var api = new LinkedHashMap<String, Object>();
        api.put("type", type.apiValue());
        api.put("instructions", instructions);
        var apiCriteria = switch (type) {
            case NOUL -> noulCriteria(name);
            case CHOICE -> choiceCriteria(name);
            case SCORE -> scoreCriteria(name);
        };
        if (apiCriteria != null) {
            api.put("criteria", apiCriteria);
        }
        return api;
    }

    private Object noulCriteria(String name) {
        if (criteria != null && !(criteria instanceof Map<?, ?>)) {
            throw invalid(name, "'criteria' of a NOUL question must be a map with the keys 'true_description' and 'false_description', or be omitted");
        }
        return criteria;
    }

    private Object choiceCriteria(String name) {
        if (criteria instanceof Map<?, ?>) {
            return criteria;
        }
        if (criteria instanceof List<?> names) {
            var options = new LinkedHashMap<String, Object>();
            names.forEach(option -> options.put(String.valueOf(option), ""));
            return options;
        }
        throw invalid(name, "'criteria' of a CHOICE question must be a map of option name to description, or a list of option names");
    }

    private Object scoreCriteria(String name) {
        if (criteria instanceof List<?>) {
            return criteria;
        }
        throw invalid(name, "'criteria' of a SCORE question must be a list of level descriptions, lowest first");
    }

    private static IllegalArgumentException invalid(String name, String reason) {
        return new IllegalArgumentException("Invalid question '%s': %s.".formatted(name, reason));
    }
}
