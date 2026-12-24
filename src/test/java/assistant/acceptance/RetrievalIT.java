package assistant.acceptance;

import assistant.knowledge.Retrieval;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_DB_URL", matches = ".+")
class RetrievalIT {
    @TempDir Path workspace;

    @ParameterizedTest
    @CsvSource({
            "text-embedding-3-small, auto, true",
            "bge-small-zh-v1.5, legacy, true",
            "local-alias, bge-small-zh-v1.5, false"
    })
    void selectsRankingByModelAndExplicitOverride(String model, String setting, boolean expectLegacyHit) throws Exception {
        try (var host = new Acceptance(workspace, Map.of(
                "spring.ai.openai.embedding.model", model, "assistant.retrieval.question-ranking", setting))) {
            host.model().replayEmbeddings(Map.of("passage", new float[]{1, 0}, "query", new float[]{1, 2}));
            host.write("example.md", "passage");
            host.api.done(host.api.submit("/index/sync", null));
            assertThat(host.retrieval().searchForQuestion("query", 5)).hasSize(expectLegacyHit ? 1 : 0);
            assertThat(host.retrieval().search("query", 5)).extracting(Retrieval.Evidence::excerpt)
                    .containsExactly("passage");
        }
    }

    @Test void calibratedQuestionsRejectDistantVectorsAndBalancePartialKeywordHits() throws Exception {
        try (var host = new Acceptance(workspace, Map.of(
                "spring.ai.openai.embedding.model", "BAAI/bge-small-zh-v1.5",
                "assistant.retrieval.question-ranking", "auto"))) {
            String lexical = "alpha optional material";
            String semantic = "Relevant conceptual answer";
            String query = "alpha beta gamma delta";
            // Query distance to the semantic passage is exactly 0.50. The unrelated query is at ~0.684.
            host.model().replayEmbeddings(Map.of(
                    lexical, new float[]{0, 0, 0, 1},
                    semantic, new float[]{1, 1, 0, 0},
                    query, new float[]{1, 0, 1, 0},
                    "alpha", new float[]{1, 0, 1, 0},
                    "unrelated", new float[]{1, 0, 0, -2}));
            host.write("notes.md", lexical + "\n\n" + semantic);
            host.api.done(host.api.submit("/index/sync", null));

            assertThat(host.retrieval().search("unrelated", 5)).extracting(Retrieval.Evidence::excerpt)
                    .containsExactly(semantic);
            var gap = host.api.answer("unrelated");
            assertThat(gap.path("gap").asBoolean()).isTrue();
            assertThat(gap.path("claims")).isEmpty();
            assertThat(host.api.answer(query).at("/claims/0/text").asText()).isEqualTo(semantic);
            assertThat(host.api.answer("alpha").at("/claims/0/text").asText()).isEqualTo(lexical);
            assertThat(host.retrieval().searchKeywords(query, 5)).extracting(Retrieval.Evidence::excerpt)
                    .containsExactly(lexical);
        }
    }

    @Test void reusesTheQueryVectorAndReadsEvidenceFromTheNewIndex() throws Exception {
        try (var host = new Acceptance(workspace)) {
            host.write("orchid.md", "LegacyCounter reports an orchid error.");
            host.api.done(host.api.submit("/index/sync", null));
            var first = host.retrieval().search("orchid", 1);
            int calls = host.model().embeddingCalls.get();
            assertThat(host.retrieval().search("orchid", 1)).isEqualTo(first);
            assertThat(host.model().embeddingCalls.get()).isEqualTo(calls);

            host.write("orchid.md", "FreshCounter handles the orchid error now.");
            host.api.done(host.api.submit("/index/sync", null));
            int afterIndex = host.model().embeddingCalls.get();
            assertThat(host.retrieval().search("orchid", 1)).extracting(Retrieval.Evidence::excerpt)
                    .containsExactly("FreshCounter handles the orchid error now.");
            assertThat(host.model().embeddingCalls.get()).isEqualTo(afterIndex);
        }
    }

    @Test void ranksLexicalAndSemanticEvidenceAndReportsNoMatches() throws Exception {
        try (var host = new Acceptance(workspace)) {
            host.write("errors.md", "LegacyCounter reports an orchid error.");
            host.write("window.md", Acceptance.NOTE);
            host.api.done(host.api.submit("/index/sync", null));

            int afterIndex = host.model().embeddingCalls.get();
            assertThat(host.retrieval().searchKeywords("orchid", 5)).extracting(Retrieval.Evidence::excerpt)
                    .containsExactly("LegacyCounter reports an orchid error.");
            assertThat(host.retrieval().searchKeywords("sliding", 5)).isEmpty();
            assertThat(host.model().embeddingCalls.get()).isEqualTo(afterIndex);
            assertThat(host.retrieval().search("orchid", 5)).extracting(Retrieval.Evidence::excerpt)
                    .containsExactly("LegacyCounter reports an orchid error.");
            assertThat(host.retrieval().search("sliding", 5)).extracting(Retrieval.Evidence::excerpt)
                    .containsExactly(Acceptance.NOTE);

            host.write("mixed.md", "The orchid sliding example explains both terms.");
            host.api.done(host.api.submit("/index/sync", null));
            assertThat(host.retrieval().search("orchid sliding", 1)).extracting(Retrieval.Evidence::excerpt)
                    .containsExactly("The orchid sliding example explains both terms.");
            assertThat(host.retrieval().search("uncovered", 5)).isEmpty();
        }
    }
}
