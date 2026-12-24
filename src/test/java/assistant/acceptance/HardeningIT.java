package assistant.acceptance;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

import static assistant.acceptance.Acceptance.JSON;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_DB_URL", matches = ".+")
class HardeningIT {
    @TempDir Path workspace;

    @Test void describesSessionEndpointsAndCsrfInThePublicContract() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var spec = JSON.readTree(host.api.web("/v3/api-docs").body());
            var paths = spec.path("paths");
            var login = paths.path("/api/v1/session/login").path("post");
            var form = login.path("requestBody").path("content").path("application/x-www-form-urlencoded").path("schema");
            assertThat(form.path("required")).extracting(JsonNode::asText).containsExactlyInAnyOrder("username", "password");
            assertThat(login.path("responses").has("204")).isTrue();
            assertThat(login.path("responses").has("401")).isTrue();
            var logout = paths.path("/api/v1/session/logout").path("post");
            assertThat(logout.path("responses").has("204")).isTrue();
            var csrf = host.api.get("/session/csrf");
            assertThat(spec.path("components").path("securitySchemes").path("csrf").path("name").asText())
                    .isEqualTo(csrf.path("headerName").asText());
            assertThat(login.path("security").path(0).has("csrf")).isTrue();
            assertThat(logout.path("security").path(0).has("session")).isTrue();
            assertThat(logout.path("security").path(0).has("csrf")).isTrue();
            assertResponseSchema(spec, paths.path("/api/v1/session/csrf").path("get"), "headerName");
            assertResponseSchema(spec, paths.path("/api/v1/session").path("get"), "username");
        }
    }

    @Test void exposesTheStatesUsedByTaskDraftAndDeliveryClients() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var spec = JSON.readTree(host.api.web("/v3/api-docs").body());
            var paths = spec.path("paths");
            var task = responseFields(spec, paths.path("/api/v1/tasks/{id}").path("get"));
            assertValues(task, "type", "INDEX", "QUESTION", "MAIL", "DRAFT");
            assertValues(task, "status", "QUEUED", "RUNNING", "DONE", "FAILED");
            assertValues(task, "resultType", "documents", "answer", "threads", "draft");
            var draft = responseFields(spec, paths.path("/api/v1/drafts/{id}").path("get"));
            assertValues(draft, "status", "EDITABLE", "REVISABLE", "LOCKED", "DISCARDED");
            var send = responseFields(spec, paths.path("/api/v1/sends/{id}").path("get"));
            assertValues(send, "status", "QUEUED", "SENDING", "SENT", "FAILED", "VERIFY");
            var citation = responseFields(spec, paths.path("/api/v1/citations/{id}").path("get"));
            var document = schemaFields(spec, citation.path("document"));
            assertValues(document, "kind", "PDF", "MARKDOWN");
            assertValues(document, "status", "READY", "INDEXING", "UNSEARCHABLE", "FAILED", "DELETED");
        }
    }

    private static void assertValues(JsonNode fields, String name, String... expected) {
        assertThat(fields.path(name).path("enum")).as(name).extracting(JsonNode::asText)
                .containsExactlyInAnyOrder(expected);
    }

    @Test void describesConflictBodiesAndRetryHeadersWithoutChangingSuccessResponses() throws Exception {
        try (var host = new Acceptance(workspace)) {
            var spec = JSON.readTree(host.api.web("/v3/api-docs").body());
            var paths = spec.path("paths");
            var save = paths.path("/api/v1/drafts/{id}").path("patch").path("responses");
            assertThat(save.has("200")).isTrue();
            var conflict = save.path("409").path("content").path("application/json").path("schema");
            var errorRef = conflict.path("$ref").asText();
            assertThat(errorRef).startsWith("#/components/schemas/");
            var fields = spec.at(errorRef.substring(1)).path("properties");
            assertThat(fields.has("message")).isTrue();
            assertThat(fields.has("current")).isTrue();
            var submit = paths.path("/api/v1/questions").path("post").path("responses");
            for (String code : new String[]{"400", "401", "403", "409", "429"}) {
                assertThat(submit.path(code).path("content").path("application/json").path("schema").path("$ref").asText())
                        .as(code).isEqualTo(errorRef);
            }
            assertThat(submit.path("429").path("headers").has("Retry-After")).isTrue();
            assertThat(submit.has("202")).isTrue();
            var read = paths.path("/api/v1/tasks/{id}").path("get").path("responses");
            assertThat(read.has("404")).isTrue();
            assertThat(read.has("409")).isFalse();
            assertThat(paths.path("/api/v1/documents/{id}/bookmark").path("get").path("responses").has("409")).isTrue();
            assertThat(paths.path("/api/v1/drafts/{id}/send").path("post").path("responses").has("503")).isTrue();
        }
    }

    @Test void protectsApiDocumentationAndAllowsOnlyConfiguredCorsOrigins() throws Exception {
        try (var host = new Acceptance(workspace, Map.of("assistant.cors-origins", "https://web.example.test"))) {
            var anonymous = new Acceptance.Api(host.address(), "/api/v1");
            assertThat(anonymous.web("/v3/api-docs").statusCode()).isEqualTo(401);
            var schema = host.api.web("/v3/api-docs");
            assertThat(schema.statusCode()).isEqualTo(200);
            var openApi = JSON.readTree(schema.body());
            var paths = openApi.path("paths");
            var question = paths.path("/api/v1/questions").path("post");
            assertThat(question.path("summary").asText()).isEqualTo("提交资料问题");
            assertThat(question.path("tags")).extracting(JsonNode::asText).contains("资料与阅读");
            assertThat(question.path("parameters")).anySatisfy(parameter -> {
                assertThat(parameter.path("name").asText()).isEqualTo("Idempotency-Key");
                assertThat(parameter.path("in").asText()).isEqualTo("header");
                assertThat(parameter.path("description").asText()).isNotBlank();
                assertThat(parameter.path("required").asBoolean()).isTrue();
            });
            assertThat(question.path("responses").has("202")).isTrue();
            var history = paths.path("/api/v1/threads/{id}").path("get");
            assertThat(history.path("parameters")).anySatisfy(parameter -> {
                assertThat(parameter.path("name").asText()).isEqualTo("through");
                assertThat(parameter.path("description").asText()).contains("省略");
                assertThat(parameter.path("required").asBoolean()).isFalse();
            });
            assertResponseSchema(openApi, paths.path("/api/v1/answers/{id}").path("get"), "claims");
            assertResponseSchema(openApi, paths.path("/api/v1/sends/{id}").path("get"), "draftId");
            assertThat(host.api.web("/swagger-ui/index.html").statusCode()).isEqualTo(200);

            var headers = Map.of("Origin", "https://web.example.test", "Access-Control-Request-Method", "PUT",
                    "Access-Control-Request-Headers", "X-CSRF-TOKEN,Content-Type");
            var allowed = anonymous.raw("OPTIONS", "/documents/doc/bookmark", null, null, null, false, headers);
            assertThat(allowed.statusCode()).isEqualTo(200);
            assertThat(allowed.headers().firstValue("Access-Control-Allow-Origin")).contains("https://web.example.test");
            var denied = anonymous.raw("OPTIONS", "/documents/doc/bookmark", null, null, null, false,
                    Map.of("Origin", "https://other.example.test", "Access-Control-Request-Method", "PUT"));
            assertThat(denied.statusCode()).isEqualTo(403);
            host.api.request("POST", "/client-errors", Map.of("kind", "navigation"), null, 204);
            host.api.request("POST", "/client-errors", Map.of("kind", "unknown"), null, 400);
        }
    }

    private static void assertResponseSchema(JsonNode openApi, JsonNode operation, String field) {
        assertThat(responseFields(openApi, operation).has(field)).isTrue();
    }

    private static JsonNode responseFields(JsonNode openApi, JsonNode operation) {
        var mediaType = operation.path("responses").path("200").path("content").elements().next();
        return schemaFields(openApi, mediaType.path("schema"));
    }

    private static JsonNode schemaFields(JsonNode openApi, JsonNode schema) {
        String schemaRef = schema.path("$ref").asText();
        assertThat(schemaRef).startsWith("#/components/schemas/");
        return openApi.at(schemaRef.substring(1)).path("properties");
    }

    @Test void limitsOwnerRequestsAndLoginAttemptsAcrossApiVersions() throws Exception {
        try (var host = new Acceptance(workspace, Map.of("assistant.api-limit.owner-per-minute", "3",
                "assistant.api-limit.login-per-minute", "2", "server.tomcat.remoteip.internal-proxies", "127\\.0\\.0\\.2"))) {
            var versioned = new Acceptance.Api(host.address(), "/api/v1");
            host.api.get("/session");
            assertThat(host.api.web("/api/v1/session").statusCode()).isEqualTo(200);
            var limited = host.api.web("/api/tasks");
            assertThat(limited.statusCode()).isEqualTo(429);
            assertThat(limited.headers().firstValue("Retry-After")).isPresent();

            assertThat(versioned.raw("POST", "/session/login", null, null, null, false).statusCode()).isEqualTo(403);
            var blocked = versioned.raw("POST", "/session/login", null, null, null, false,
                    Map.of("X-Forwarded-For", "203.0.113.8"));
            assertThat(blocked.statusCode()).isEqualTo(429);
            assertThat(versioned.web("/actuator/health/liveness").statusCode()).isEqualTo(200);
        }
    }

    @Test void restoresTraceContextAndExecutesPreviouslyQueuedTasksAfterRestart() throws Exception {
        String traceId = "0123456789abcdef0123456789abcdef";
        var traceIds = new ConcurrentLinkedQueue<String>();
        var logger = (Logger) LoggerFactory.getLogger("assistant.task.JobRunner");
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) {
                String trace = event.getMDCPropertyMap().get("traceId");
                if (trace != null) traceIds.add(trace);
            }
        };
        appender.start();
        try (var host = new Acceptance(workspace, Map.of("management.tracing.sampling.probability", "1"))) {
            host.stopWorker();
            var accepted = host.api.raw("POST", "/questions", "{\"question\":\"uncovered\"}",
                    "application/json", "trace-fixture", true, Map.of("traceparent", "00-" + traceId + "-89abcdef01234567-01"));
            assertThat(accepted.statusCode()).isEqualTo(202);
            String tracked = JSON.readTree(accepted.body()).path("taskId").asText();
            String legacy = host.api.submit("/questions", Map.of("question", "legacy queue item"));
            host.sql().update("update scheduled_tasks set task_data=null where task_instance=?", legacy);
            host.sql().update("update scheduled_tasks set execution_time=now()+interval '5 minutes' where task_instance in (?,?)",
                    tracked, legacy);
            host.restart();
            logger.addAppender(appender);
            host.sql().update("update scheduled_tasks set execution_time=now() where task_instance in (?,?)", tracked, legacy);
            var recovered = host.signIn();
            recovered.done(tracked);
            recovered.done(legacy);
            assertThat(traceIds).contains(traceId);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
