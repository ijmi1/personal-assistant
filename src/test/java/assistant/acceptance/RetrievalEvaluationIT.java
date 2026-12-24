package assistant.acceptance;

import assistant.common.Store;
import assistant.knowledge.Retrieval;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_DB_URL", matches = ".+")
class RetrievalEvaluationIT {
    private static final int K = 5;
    @TempDir Path workspace;

    @Test void comparesKeywordAndHybridOnTheSameLabeledPassages() throws Exception {
        compare("v1", 32, 40, 32);
    }

    @Test void replaysDevelopmentSplitThroughPostgres() throws Exception {
        compare("dev", 48, 64, 48);
    }

    private void compare(String split, int passageCount, int questionCount, int answerableCount) throws Exception {
        Path data = Path.of("src/test/resources/k02", split);
        Path output = Path.of("target", "k02-retrieval-" + split + ".json");
        var texts = new LinkedHashMap<String, String>();
        var passageIds = new HashMap<String, String>();
        for (String line : Files.readAllLines(data.resolve("passages.tsv"))) {
            String[] fields = line.split("\t");
            assertThat(fields).hasSize(2);
            assertThat(texts.put(fields[0], fields[1])).isNull();
            assertThat(passageIds.put(fields[1], fields[0])).isNull();
        }
        assertThat(passageIds).hasSize(passageCount);
        String note = String.join("\n\n", texts.values());
        var questions = new ArrayList<Question>();
        for (String line : Files.readAllLines(data.resolve("questions.tsv"))) {
            String[] fields = line.split("\t");
            assertThat(fields).hasSize(4);
            var item = new Question(fields[0], fields[1], fields[2], fields[3]);
            assertThat(texts.put(item.id(), item.text())).isNull();
            if (item.answerable()) assertThat(passageIds).containsValue(item.gold());
            questions.add(item);
        }
        assertThat(questions).hasSize(questionCount);
        assertThat(questions.stream().filter(Question::answerable).count()).isEqualTo(answerableCount);

        var pairs = new ArrayList<Comparison>();
        try (var host = new Acceptance(workspace, Map.of(
                "spring.ai.openai.embedding.model", "bge-small-zh-v1.5",
                "assistant.retrieval.question-ranking", "auto",
                "assistant.embedding-profile", "k02-bge-small-zh-v1.5"))) {
            host.model().replayEmbeddings(loadVectors(data, texts));
            host.write("study.md", note);
            host.api.done(host.api.submit("/index/sync", null));
            var doc = host.api.get("/documents").get(0);
            assertThat(Acceptance.state(doc)).isEqualTo("READY");
            var retrieval = host.retrieval();
            for (var question : questions) {
                var keywords = retrieval.searchKeywords(question.text(), K);
                var hybrid = retrieval.search(question.text(), K);
                var optimized = retrieval.searchForQuestion(question.text(), K);
                pairs.add(new Comparison(question, ids(keywords, passageIds), ids(hybrid, passageIds),
                        ids(optimized, passageIds)));
            }
            assertThat(host.api.get("/documents").get(0)).isEqualTo(doc);
        }
        var report = new Report(split, "bge-small-zh-v1.5", K, summarize(pairs, Comparison::keywords),
                summarize(pairs, Comparison::hybrid), summarize(pairs, Comparison::optimized), pairs);
        Acceptance.JSON.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
        System.out.printf("K02 %s keywords=%s hybrid=%s optimized=%s%n", output,
                report.keywords(), report.hybrid(), report.optimized());
    }

    private static Map<String, float[]> loadVectors(Path data, Map<String, String> texts) throws IOException {
        var vectors = new HashMap<String, float[]>();
        var seen = new HashSet<String>();
        for (String line : Files.readAllLines(data.resolve("vectors.tsv"))) {
            String[] fields = line.split("\t");
            assertThat(fields).hasSize(3);
            assertThat(seen.add(fields[0])).isTrue();
            String text = texts.get(fields[0]);
            assertThat(text).as(fields[0]).isNotBlank();
            assertThat(Store.hash(text.getBytes(StandardCharsets.UTF_8))).as(fields[0]).isEqualTo(fields[1]);
            byte[] bytes = Base64.getDecoder().decode(fields[2]);
            assertThat(bytes).hasSize(512 * Float.BYTES);
            var values = new float[512];
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values);
            assertThat(vectors.put(text, values)).as(fields[0]).isNull();
        }
        assertThat(seen).isEqualTo(texts.keySet());
        return vectors;
    }

    private static List<String> ids(List<Retrieval.Evidence> hits, Map<String, String> passageIds) {
        var ids = hits.stream().map(hit -> passageIds.get(hit.excerpt())).toList();
        assertThat(ids).hasSizeLessThanOrEqualTo(K).doesNotContainNull().doesNotHaveDuplicates();
        return ids;
    }

    private static Scores summarize(List<Comparison> pairs, Function<Comparison, List<String>> results) {
        int answerable = 0, first = 0, hits = 0, falsePositives = 0;
        double reciprocalRanks = 0;
        for (var pair : pairs) {
            var top = results.apply(pair);
            if (!pair.question().answerable()) {
                if (!top.isEmpty()) falsePositives++;
                continue;
            }
            answerable++;
            int rank = top.indexOf(pair.question().gold()) + 1;
            if (rank == 1) first++;
            if (rank > 0) {
                hits++;
                reciprocalRanks += 1.0 / rank;
            }
        }
        return new Scores(answerable, first, hits, reciprocalRanks / answerable,
                pairs.size() - answerable, falsePositives);
    }

    record Question(String id, String group, String gold, String text) {
        boolean answerable() { return !gold.equals("-"); }
    }
    record Comparison(Question question, List<String> keywords, List<String> hybrid, List<String> optimized) {}
    record Scores(int answerable, int hitsAt1, int hitsAt5, double mrrAt5, int unanswerable, int falsePositives) {}
    record Report(String version, String model, int k, Scores keywords, Scores hybrid, Scores optimized,
                  List<Comparison> cases) {}
}
