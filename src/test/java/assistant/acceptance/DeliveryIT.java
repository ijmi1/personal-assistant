package assistant.acceptance;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.Multipart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static assistant.acceptance.Acceptance.id;
import static assistant.acceptance.Acceptance.state;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_DB_URL", matches = ".+")
class DeliveryIT {
    @TempDir Path workspace;

    @Test void sendFinalVersion() throws Exception {
        try (var host = new Acceptance(workspace); var clicks = Executors.newFixedThreadPool(2)) {
            var desktop = host.api;
            var phone = host.signIn();
            host.incoming("算法讨论", "请用 Java 解释。", null);
            desktop.done(desktop.submit("/mail/sync", null));
            var thread = desktop.get("/threads").get(0);
            String threadId = id(thread);
            String message = thread.path("latestMessageId").asText();
            String draft = "/drafts/" + id(desktop.draft(threadId, message));
            assertThat(phone.get(draft).path("revision").asInt()).isEqualTo(1);
            var edited = DraftIT.edited("这是确认的最终正文。", List.of(Map.of("name", "example.txt", "base64", "AQID")));
            desktop.request("PATCH", draft, Map.of("revision", 1, "content", edited), "edit-final", 200);
            phone.request("POST", draft + "/send", Map.of("revision", 1), null, 409);
            assertThat(host.outgoing()).isEmpty();
            var first = clicks.submit(() -> desktop.request("POST", draft + "/send", Map.of("revision", 2), null, 202));
            var second = clicks.submit(() -> phone.request("POST", draft + "/send", Map.of("revision", 2), null, 202));
            String send = id(first.get());
            assertThat(id(second.get())).isEqualTo(send);
            desktop.waitFor("/sends/" + send, node -> state(node).equals("SENT"));
            assertThat(host.outgoing()).hasSize(1);
            var accepted = host.outgoing().getFirst();
            assertThat(accepted.getSubject()).isEqualTo("Re: Java");
            var multipart = (Multipart) accepted.getContent();
            assertThat(multipart.getBodyPart(0).getContent().toString().strip()).isEqualTo("这是确认的最终正文。");
            assertThat(multipart.getBodyPart(1).getFileName()).isEqualTo("example.txt");
            assertThat(multipart.getBodyPart(1).getInputStream().readAllBytes()).containsExactly(1, 2, 3);

            String uncertain = "/drafts/" + id(desktop.draft(threadId, message));
            host.sender().next.set(Acceptance.TestSender.Outcome.LOSE_RECEIPT);
            String pending = id(desktop.request("POST", uncertain + "/send", Map.of("revision", 1), null, 202));
            desktop.waitFor("/sends/" + pending, node -> state(node).equals("VERIFY"));
            assertThat(host.outgoing()).hasSize(2);
            host.restart();
            var recovered = host.signIn();
            assertThat(state(recovered.get("/sends/" + pending))).isEqualTo("VERIFY");
            JsonNode repeated = recovered.request("POST", uncertain + "/send", Map.of("revision", 1), null, 202);
            assertThat(id(repeated)).isEqualTo(pending);
            assertThat(host.outgoing()).hasSize(2);
        }
    }

    @Test void retriesOnlyANewRevisionAndSendsItsFrozenAttachmentAfterRestart() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var api = host.api;
            host.incoming("附件", "请发送示例。", null);
            api.done(api.submit("/mail/sync", null));
            var thread = api.get("/threads").get(0);
            String draft = "/drafts/" + id(api.draft(id(thread), thread.path("latestMessageId").asText()));
            host.sender().next.set(Acceptance.TestSender.Outcome.REJECT);
            String rejected = id(api.request("POST", draft + "/send", Map.of("revision", 1), null, 202));
            api.waitFor("/sends/" + rejected, node -> state(node).equals("FAILED"));
            assertThat(state(api.get(draft))).isEqualTo("REVISABLE");
            assertThat(id(api.request("POST", draft + "/send", Map.of("revision", 1), null, 202))).isEqualTo(rejected);
            assertThat(host.outgoing()).isEmpty();

            var source = Files.write(workspace.resolve("example.txt"), new byte[]{1, 2, 3});
            var content = DraftIT.edited("更正后的附件", List.of(Map.of("name", "example.txt",
                    "base64", Base64.getEncoder().encodeToString(Files.readAllBytes(source)))));
            api.request("PATCH", draft, Map.of("revision", 1, "content", content), "correct", 200);
            assertThat(state(api.get(draft))).isEqualTo("EDITABLE");
            host.stopWorker();
            String queued = id(api.request("POST", draft + "/send", Map.of("revision", 2), null, 202));
            assertThat(queued).isNotEqualTo(rejected);
            Files.write(source, new byte[]{9, 9, 9});
            api.request("PATCH", draft, Map.of("revision", 2, "content", content), "locked-edit", 409);
            assertThat(host.outgoing()).isEmpty();

            host.restart();
            var phone = host.signIn();
            phone.waitFor("/sends/" + queued, node -> state(node).equals("SENT"));
            assertThat(state(phone.get("/sends/" + rejected))).isEqualTo("FAILED");
            assertThat(host.outgoing()).hasSize(1);
            var received = (Multipart) host.outgoing().getFirst().getContent();
            assertThat(received.getBodyPart(1).getInputStream().readAllBytes()).containsExactly(1, 2, 3);
        }
    }

    @Test void reconcilesLostReceiptsButKeepsPartialDeliveryLockedForManualReview() throws Exception {
        // Deliver to the owner so GreenMail's IMAP folder contains a copy with the actual Message-ID.
        try (var host = new Acceptance(workspace, Map.of("assistant.mail.sent-folder", "INBOX",
                "assistant.schedule.reconcile-ms", "300"))) {
            var api = host.api;
            host.incoming("核对发送", "请回复。", null);
            api.done(api.submit("/mail/sync", null));
            var thread = api.get("/threads").get(0);
            String partial = addressedDraft(api, thread, List.of(Acceptance.OWNER, Acceptance.CLASSMATE));
            String lost = addressedDraft(api, thread, List.of(Acceptance.OWNER));
            host.sender().next.set(Acceptance.TestSender.Outcome.PARTIAL);
            String first = id(api.request("POST", partial + "/send", Map.of("revision", 2), null, 202));
            var pending = api.waitFor("/sends/" + first, node -> state(node).equals("VERIFY"));
            assertThat(pending.path("error").asText()).contains("部分收件人", "核对", "暂停重发");

            host.sender().next.set(Acceptance.TestSender.Outcome.LOSE_RECEIPT);
            String second = id(api.request("POST", lost + "/send", Map.of("revision", 2), null, 202));
            api.waitFor("/sends/" + second, node -> state(node).equals("SENT"));
            assertThat(state(api.get("/sends/" + first))).isEqualTo("VERIFY");
            assertThat(state(api.get(partial))).isEqualTo("LOCKED");
            assertThat(id(api.request("POST", partial + "/send", Map.of("revision", 2), null, 202))).isEqualTo(first);
            assertThat(host.outgoing()).hasSize(2);
        }
    }

    private static String addressedDraft(Acceptance.Api api, JsonNode thread, List<String> recipients) throws Exception {
        String draft = "/drafts/" + id(api.draft(id(thread), thread.path("latestMessageId").asText()));
        var content = new HashMap<>(DraftIT.edited("核对正文", List.of()));
        content.put("to", recipients);
        api.request("PATCH", draft, Map.of("revision", 1, "content", content), "address-" + draft, 200);
        return draft;
    }
}
