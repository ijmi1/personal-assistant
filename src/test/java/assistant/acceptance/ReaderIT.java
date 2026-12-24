package assistant.acceptance;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static assistant.acceptance.Acceptance.NOTE;
import static assistant.acceptance.Acceptance.id;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_DB_URL", matches = ".+")
class ReaderIT {
    @TempDir Path workspace;

    @Test void canSaveTheInitialAndFallbackMarkdownBookmarkWithoutRepairingItsAnchor() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var api = host.api;
            host.write("lesson.md", "# Java\n\n" + NOTE);
            api.done(api.submit("/index/sync", null));
            String path = "/documents/" + id(api.get("/documents").get(0)) + "/bookmark";
            var initial = api.get(path);
            assertThat(initial.path("revision").asInt(-1)).isZero();
            host.write("lesson.md", "# 尚未同步");
            api.request("GET", path, null, null, 409);
            host.write("lesson.md", "# Java\n\n" + NOTE);
            var saved = api.request("PUT", path, initial, "start", 200);
            assertThat(saved.path("anchor")).isEqualTo(initial.path("anchor"));
            assertThat(saved.path("anchor").path("heading").path(0).asText()).isEqualTo("Java");

            host.write("lesson.md", "# 全新课程\n\n完全不同的内容。");
            api.done(api.submit("/index/sync", null));
            var reset = host.signIn().get(path);
            assertThat(reset.path("notice").asText()).contains("重新选择");
            assertThat(reset.path("revision").asInt()).isEqualTo(1);
            assertThat(reset.path("anchor").path("paragraph").asInt()).isEqualTo(1);
            var updated = api.request("PUT", path, reset, "reset", 200);
            assertThat(updated.path("anchor")).isEqualTo(reset.path("anchor"));
            assertThat(updated.path("anchor").path("heading").path(0).asText()).isEqualTo("全新课程");
            assertThat(updated.path("revision").asInt()).isEqualTo(2);
        }
    }

    @Test void followCitation() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var api = host.api;
            host.write("note.md", "# Java\n\n" + NOTE);
            Acceptance.pdf(host.documents.resolve("book.pdf"), "Intro", "Background", "needle PDF exact page");
            api.done(api.submit("/index/sync", null));
            String md = citation(api.answer("while"));
            assertThat(api.get(md).path("anchor").path("paragraph").asInt()).isEqualTo(2);
            String pdf = citation(api.answer("needle PDF"));
            assertThat(api.get(pdf).path("anchor").path("page").asInt()).isEqualTo(3);

            host.write("note.md", "# 算法\n\n导言。\n\n## Java\n\n" + NOTE);
            Acceptance.pdf(host.documents.resolve("book.pdf"), "Preface", "Intro", "Background", "needle PDF exact page");
            assertThat(api.get(md).path("reason").asText()).contains("变化");
            api.done(api.submit("/index/sync", null));
            var movedPage = api.get(pdf);
            assertThat(movedPage.path("changed").asBoolean()).isTrue();
            assertThat(movedPage.path("anchor").path("page").asInt()).isEqualTo(4);
            var relocated = api.get(md);
            assertThat(relocated.path("changed").asBoolean()).isTrue();
            assertThat(relocated.path("anchor").path("paragraph").asInt()).isEqualTo(4);

            host.write("note.md", "# 甲\n\n" + NOTE + "\n\n# 乙\n\n" + NOTE);
            Acceptance.pdf(host.documents.resolve("book.pdf"), "Intro", "Different content");
            api.done(api.submit("/index/sync", null));
            assertThat(api.get(md).path("reason").asText()).contains("多处匹配");
            var missing = api.get(pdf);
            assertThat(missing.path("anchor").isNull()).isTrue();
            assertThat(missing.path("reason").asText()).contains("未找到");
            Files.delete(host.documents.resolve("note.md"));
            api.done(api.submit("/index/sync", null));
            assertThat(api.get(md).path("reason").asText()).contains("已删除");
        }
    }

    @Test void resumeAcrossDevices() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var desktop = host.api;
            var phone = host.signIn();
            host.write("note.md", "# Java\n\n" + NOTE);
            Acceptance.pdf(host.documents.resolve("book.pdf"), "one", "two", "needle PDF", "four",
                    "five", "six", "seven", "eight", "nine");
            desktop.done(desktop.submit("/index/sync", null));
            var docs = desktop.get("/documents");
            String pdf = "/documents/" + id(docs.get(0)) + "/bookmark";
            var saved = desktop.request("PUT", pdf, position(docs.get(0), Map.of("page", 8), 0.5, 0), "pdf-first", 200);
            phone.get(citation(phone.answer("needle PDF")));
            assertThat(phone.get(pdf)).isEqualTo(saved);
            var conflict = desktop.request("PUT", pdf, position(docs.get(0), Map.of("page", 2), 0, 0), "late", 409);
            assertThat(conflict.path("current")).isEqualTo(saved);
            assertThat(desktop.request("PUT", pdf, position(docs.get(0), Map.of("page", 8), 0.5, 0), "pdf-first", 200))
                    .isEqualTo(saved);

            String markdown = "/documents/" + id(docs.get(1)) + "/bookmark";
            var mdCitation = desktop.get(citation(desktop.answer("while")));
            var md = desktop.request("PUT", markdown, position(docs.get(1), mdCitation.path("anchor"), 0.35, 0), "md-first", 200);
            phone.get(citation(phone.answer("while")));
            assertThat(phone.get(markdown)).isEqualTo(md);

            host.write("note.md", "# 新版\n\n导言。\n\n" + NOTE);
            desktop.done(desktop.submit("/index/sync", null));
            var moved = phone.get(markdown);
            assertThat(moved.path("anchor").path("paragraph").asInt()).isEqualTo(3);
            assertThat(moved.path("ratio").asDouble()).isEqualTo(0.35);
            assertThat(moved.path("revision")).isEqualTo(md.path("revision"));
            assertThat(moved.path("notice").asText()).contains("已定位");
            assertThat(desktop.request("PUT", markdown, md, "old-edition", 409).path("current")).isEqualTo(moved);
        }
    }

    private static Map<String, Object> position(JsonNode doc, Object anchor, double ratio, int revision) {
        return Map.of("version", doc.path("version").asText(), "anchor", anchor, "ratio", ratio, "revision", revision);
    }

    private static String citation(JsonNode answer) {
        return "/citations/" + answer.path("claims").get(0).path("citationIds").get(0).asText();
    }
}
