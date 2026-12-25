package io.kestra.plugin.gemini;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Builder
@Getter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@Schema(
    title = "Answer",
    description = "The answer to one question. Only the fields matching the question type are set."
)
public class DecisionAnswer {

    @Schema(title = "Answer type", description = "Matches the question type: `NOUL`, `CHOICE` or `SCORE`.")
    private DecisionType type;

    @Schema(title = "Yes probability", description = "Only for `NOUL`: the probability that the answer is yes, from 0 to 1.")
    private Double noul;

    @Schema(title = "Chosen option", description = "Only for `CHOICE`: the option with the highest probability.")
    private String choice;

    @Schema(
        title = "Expected score",
        description = "Only for `SCORE`: the probability-weighted level index, where 0 is the lowest level. It can fall between two levels."
    )
    private Double score;

    @Schema(title = "Legend", description = "Only for `SCORE`: each level index mapped to its description.")
    private Map<String, String> legend;

    @Schema(title = "Probabilities", description = "Only for `CHOICE` and `SCORE`: the probability of each option or level.")
    private Map<String, Double> probabilities;

    @Schema(title = "Confidence", description = "How certain the model is, from 0 to 1. Its calculation depends on the question type and the model version.")
    private Double confidence;
}
