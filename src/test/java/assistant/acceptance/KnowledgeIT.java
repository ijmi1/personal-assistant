package assistant.acceptance;

import assistant.task.Jobs;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static assistant.acceptance.Acceptance.NOTE;
import static assistant.acceptance.Acceptance.id;
import static assistant.acceptance.Acceptance.state;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_DB_URL", matches = ".+")
class KnowledgeIT {
    @TempDir Path workspace;

    private enum Change { EDIT, DELETE, EDIT_THEN_REVERT }

    @Test void lateIndexCannotReplaceANewerVersion() throws Exception {
        lateIndex(Change.EDIT);
    }

    @Test void lateIndexCannotRestoreADeletedFile() throws Exception {
        lateIndex(Change.DELETE);
    }

    @Test void latePublicationCannotRollBackTheIndexedVersionWhenOriginalBytesReturn() throws Exception {
        lateIndex(Change.EDIT_THEN_REVERT);
    }

    private void lateIndex(Change change) throws Exception {
        try (var host = new Acceptance(workspace)) {
            var api = host.api;
            String legacy = "LegacyCounter contains the old definition.";
            String fresh = "FreshCounter contains the new definition.";
            host.write("counter.md", legacy);
            var embeddingStarted = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            host.model().beforeNextEmbedding.set(() -> {
                embeddingStarted.countDown();
                try {
                    if (!release.await(45, TimeUnit.SECONDS)) throw new IllegalStateException("Old index timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            });
            String old, newer;
            JsonNode published;
            try {
                old = api.submit("/index/sync", null);
                assertThat(embeddingStarted.await(15, TimeUnit.SECONDS)).as("old scan reached embedding").isTrue();
                assertThat(api.submit("/index/sync", null)).as("ordinary HTTP requests coalesce").isEqualTo(old);
                if (change == Change.DELETE) {
                    Files.delete(host.documents.resolve("counter.md"));
                } else {
                    host.write("counter.md", fresh);
                }
                // Only the fixture submits an unscoped job. Both runs use the real scheduler and indexer.
                newer = host.jobs().submit(new Jobs.JobSpec("INDEX", "documents", null), "independent-index").taskId();
                assertThat(newer).isNotEqualTo(old);
                api.done(newer);
                published = api.get("/documents");
                if (change == Change.DELETE) {
                    assertThat(published).isEmpty();
                } else {
                    assertThat(published).hasSize(1);
                    assertThat(state(published.get(0))).isEqualTo("READY");
                }
                assertThat(state(api.get("/tasks/" + old))).isEqualTo("RUNNING");
                // With A back on disk, re-reading the file alone cannot protect the already published B.
                if (change == Change.EDIT_THEN_REVERT) host.write("counter.md", legacy);
            } finally {
                release.countDown();
            }
            var late = api.waitFor("/tasks/" + old, task -> !state(task).equals("RUNNING"));
            if (change == Change.EDIT_THEN_REVERT) {
                assertThat(state(late)).isEqualTo("DONE");
            } else {
                assertThat(state(late)).isEqualTo("FAILED");
                assertThat(late.path("error").asText()).contains("部分资料索引未完成");
            }
            assertThat(state(api.get("/tasks/" + newer))).isEqualTo("DONE");
            assertThat(api.get("/documents")).isEqualTo(published);
            assertThat(host.retrieval().search("LegacyCounter", 5)).isEmpty();
            var obsoleteAnswer = api.answer("LegacyCounter");
            assertThat(obsoleteAnswer.path("gap").asBoolean()).isTrue();
            assertThat(obsoleteAnswer.path("claims")).isEmpty();
            if (change != Change.DELETE) {
                assertThat(host.retrieval().search("FreshCounter", 5)).singleElement()
                        .satisfies(hit -> assertThat(hit.excerpt()).isEqualTo(fresh));
                // Match the published version again for citation resolution, without another scan.
                if (change == Change.EDIT_THEN_REVERT) host.write("counter.md", fresh);
                var answer = api.answer("FreshCounter");
                var ref = answer.path("claims").path(0).path("citationIds").path(0).asText();
                var source = api.get("/citations/" + ref);
                assertThat(source.path("excerpt").asText()).isEqualTo(fresh);
                assertThat(source.path("anchor").path("paragraph").asInt()).isEqualTo(1);
                assertThat(source.path("document")).isEqualTo(published.get(0));
            }
        }
    }

    @Test void syncChanges() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var api = host.api;
            host.write("counter.md", "LegacyCounter is the original implementation.");
            host.write("invalid.pdf", "not a PDF");
            Acceptance.pdf(host.documents.resolve("scan.pdf"), "");
            String key = "scan-initial";
            var accepted = api.request("POST", "/index/sync", null, key, 202);
            assertThat(api.request("POST", "/index/sync", null, key, 202)).isEqualTo(accepted);
            api.done(accepted.path("taskId").asText());
            var listed = api.get("/documents");
            assertThat(listed).hasSize(3);
            assertThat(state(listed.get(0))).isEqualTo("READY");
            assertThat(state(listed.get(1))).isEqualTo("FAILED");
            assertThat(state(listed.get(2))).isEqualTo("UNSEARCHABLE");
            String document = id(listed.get(0));
            assertThat(api.answer("LegacyCounter").toString()).contains("original implementation");

            host.write("counter.md", "FreshCounter uses the revised implementation.");
            api.done(api.submit("/index/sync", null));
            assertThat(api.answer("FreshCounter").toString()).contains("revised implementation");
            assertThat(api.answer("LegacyCounter").path("claims")).isEmpty();

            Files.move(host.documents.resolve("counter.md"), host.documents.resolve("renamed.md"));
            api.done(api.submit("/index/sync", null));
            var renamed = api.get("/documents");
            assertThat(renamed).hasSize(3);
            assertThat(id(renamed.get(1))).isEqualTo(document);
            assertThat(renamed.get(1).path("name").asText()).isEqualTo("renamed.md");

            Files.delete(host.documents.resolve("renamed.md"));
            api.done(api.submit("/index/sync", null));
            assertThat(api.get("/documents")).hasSize(2);
            assertThat(api.answer("FreshCounter").path("gap").asBoolean()).isTrue();

            host.write("changing.md", "LegacyCounter was edited during embedding.");
            host.model().beforeNextEmbedding.set(() -> {
                try {
                    Files.writeString(host.documents.resolve("changing.md"), "FreshCounter is ready to publish.");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            String obsolete = api.submit("/index/sync", null);
            api.waitFor("/tasks/" + obsolete, node -> state(node).equals("FAILED"));
            assertThat(api.answer("LegacyCounter").path("gap").asBoolean()).isTrue();
            api.done(api.submit("/index/sync", null));
            assertThat(api.answer("FreshCounter").toString()).contains("ready to publish");

            Files.move(host.documents, workspace.resolve("offline"));
            String unavailable = api.submit("/index/sync", null);
            assertThat(api.waitFor("/tasks/" + unavailable, node -> state(node).equals("FAILED")).path("error").asText())
                    .contains("资料目录不可达");
            assertThat(api.get("/documents")).hasSize(3);
        }
    }

    @Test void answerFromSources() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var api = host.api;
            host.write("算法.md", "# Java\n\n" + NOTE);
            api.done(api.submit("/index/sync", null));
            for (String question : new String[]{"滑动窗口为什么要用 while？", "为什么必须反复缩小？", "while"}) {
                var answer = api.answer(question);
                assertThat(answer.path("claims")).hasSize(1);
                var claim = answer.path("claims").get(0);
                assertThat(claim.path("text").asText()).isEqualTo(NOTE);
                String citation = claim.path("citationIds").get(0).asText();
                assertThat(api.get("/citations/" + citation).path("excerpt").asText()).isEqualTo(NOTE);
            }
            assertThat(api.answer("uncovered topic").path("gap").asBoolean()).isTrue();
            String key = "same-question";
            var request = Map.of("question", "why while?");
            var accepted = api.request("POST", "/questions", request, key, 202);
            assertThat(api.request("POST", "/questions", request, key, 202)).isEqualTo(accepted);
            api.request("POST", "/questions", Map.of("question", "other"), key, 409);
        }
    }
}
