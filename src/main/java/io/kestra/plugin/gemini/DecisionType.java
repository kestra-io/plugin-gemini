package io.kestra.plugin.gemini;

import java.util.Arrays;
import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonCreator;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(
    title = "Question type",
    description = "`NOUL` returns the probability of yes, `CHOICE` picks one option, `SCORE` rates along ordered levels."
)
public enum DecisionType {
    NOUL,
    CHOICE,
    SCORE;

    // Gemini sends and expects the lowercase form, flows use the uppercase one.
    @JsonCreator
    public static DecisionType fromValue(String value) {
        return Arrays.stream(values())
            .filter(type -> value != null && type.name().equalsIgnoreCase(value.trim()))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Invalid question type '%s'. Set 'type' to one of: NOUL, CHOICE, SCORE.".formatted(value)));
    }

    String apiValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
