package assistant.acceptance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static assistant.acceptance.Acceptance.id;
import static assistant.acceptance.Acceptance.state;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_DB_URL", matches = ".+")
class TaskIT {
    @TempDir Path workspace;

    @Test void resumeAfterRestart() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var anonymous = new Acceptance.Api(host.address());
            anonymous.request("GET", "/tasks", null, null, 401);
            var unauthenticatedWrite = host.api.raw("POST", "/questions", "{\"question\":\"while\"}",
                    "application/json", "missing-token", false);
            assertThat(unauthenticatedWrite.statusCode()).isEqualTo(403);

            host.stopWorker();
            String task = host.api.submit("/questions", Map.of("question", "uncovered"));
            assertThat(state(host.api.get("/tasks/" + task))).isEqualTo("QUEUED");
            interrupt(host, task, 1);
            host.restart();
            var phone = host.signIn();
            var restored = phone.done(task);
            assertThat(restored.path("resultType").asText()).isEqualTo("answer");
            assertThat(phone.get("/answers/" + restored.path("resultId").asText()).path("gap").asBoolean()).isTrue();
            assertThat(phone.get("/tasks")).hasSize(1);
        }
    }

    @Test void reportsExhaustedAttemptsOnTheSameTaskAfterRestart() throws Exception {
        try (var host = new Acceptance(workspace)) {
            host.stopWorker();
            String task = host.api.submit("/questions", Map.of("question", "while"));
            interrupt(host, task, 3);
            host.restart();
            var phone = host.signIn();
            var failed = phone.waitFor("/tasks/" + task, node -> state(node).equals("FAILED"));
            assertThat(id(failed)).isEqualTo(task);
            assertThat(failed.path("error").asText()).contains("多次中断", "重新提交");
            assertThat(failed.path("resultId").isNull()).isTrue();
            assertThat(phone.get("/tasks")).hasSize(1);
        }
    }

    @Test void resumesOneDraftAcrossDevicesAndWaitsForExplicitConfirmation() throws Exception {
        try (var host = new Acceptance(workspace)) {
            host.incoming("算法", "请说明。", null);
            var desktop = host.api;
            desktop.done(desktop.submit("/mail/sync", null));
            var thread = desktop.get("/threads").get(0);
            String path = "/threads/" + id(thread) + "/drafts";
            var input = Map.of("messageId", thread.path("latestMessageId").asText());
            host.stopWorker();
            String task = desktop.submit(path, input);
            assertThat(host.signIn().submit(path, input)).isEqualTo(task);
            interrupt(host, task, 1);
            host.restart();
            var phone = host.signIn();
            var restored = phone.done(task);
            assertThat(restored.path("resultType").asText()).isEqualTo("draft");
            String draft = "/drafts/" + restored.path("resultId").asText();
            var saved = phone.request("PATCH", draft, Map.of("revision", 1,
                    "content", DraftIT.edited("重启后编辑的正文", List.of())), "after-restart", 200);
            assertThat(saved.path("revision").asInt()).isEqualTo(2);
            assertThat(phone.get("/sends")).isEmpty();
            assertThat(host.outgoing()).isEmpty();
            String send = id(phone.request("POST", draft + "/send", Map.of("revision", 2), null, 202));
            phone.waitFor("/sends/" + send, node -> state(node).equals("SENT"));
            assertThat(host.outgoing()).hasSize(1);
            assertThat(host.outgoing().getFirst().getContent().toString().strip()).isEqualTo("重启后编辑的正文");
        }
    }

    private static void interrupt(Acceptance host, String task, int attempts) {
        host.sql().update("update tasks set status='RUNNING',attempts=? where id=?", attempts, task);
        host.sql().update("""
                update scheduled_tasks set picked=true,picked_by='interrupted',
                last_heartbeat=now()-interval '5 minutes' where task_instance=?
                """, task);
    }
}
