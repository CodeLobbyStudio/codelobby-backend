package pl.codelobby.lobby;

import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/** Separate bounds for private Runner reports stored after successful preparation. */
final class FrozenSuiteReports {
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(5_333_336)
                            .maxDocumentLength(12_000_000).maxNestingDepth(4).build())
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private FrozenSuiteReports() {}

    static Map<String, String> read(String payload) {
        return payload == null ? Map.of() : JSON.readValue(payload, new TypeReference<>() {});
    }
}
