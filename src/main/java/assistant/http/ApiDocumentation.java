package assistant.http;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.servers.Server;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
@OpenAPIDefinition(servers = @Server(url = "/"), info = @Info(title = "个人学习助手 API", version = "v1",
        description = """
                业务接口使用 JSESSIONID 会话。通过 POST /api/v1/session/login 提交 username 和 password 表单字段登录，
                通过 POST /api/v1/session/logout 退出。登录与写操作均需从 GET /api/v1/session/csrf 获取
                headerName 和 token，并将令牌放入对应请求头。登录后重新获取令牌。
                """))
@SecurityScheme(name = "session", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.COOKIE, paramName = "JSESSIONID")
@SecurityScheme(name = "csrf", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.HEADER, paramName = "X-CSRF-TOKEN",
        description = "使用当前会话的 /session/csrf 响应中的 token，登录后重新获取。")
class ApiDocumentation {
    static final String IDEMPOTENCY_KEY = "同一请求重试时复用此键。新的操作使用新键，同键提交不同输入会返回 409。";
    private static final String SESSION = "/api/v1/session";

    @Bean
    OpenApiCustomizer httpContract() {
        return api -> {
            // These endpoints are handled by Spring Security filters, outside MVC controller discovery.
            var form = new ObjectSchema().addProperty("username", new StringSchema())
                    .addProperty("password", new StringSchema().format("password"))
                    .addRequiredItem("username").addRequiredItem("password");
            var login = sessionOperation("login", "登录并建立会话").requestBody(new RequestBody().required(true)
                    .content(new Content().addMediaType("application/x-www-form-urlencoded", new MediaType().schema(form))));
            api.path(SESSION + "/login", new PathItem().post(login));
            api.path(SESSION + "/logout", new PathItem().post(sessionOperation("logout", "退出当前会话")));
            api.getComponents().addSchemas("ApiError", new ObjectSchema()
                    .addProperty("message", new StringSchema().description("可展示的错误原因"))
                    .addProperty("current", new Schema<>().description("冲突时可返回最新草稿或书签，其他情况为空或省略"))
                    .addRequiredItem("message"));
            api.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, operation) ->
                    describeHttp(path, method, operation)));
        };
    }

    private static Operation sessionOperation(String id, String summary) {
        return new Operation().operationId(id).summary(summary).addTagsItem("会话")
                .responses(new ApiResponses().addApiResponse("204", new ApiResponse().description("操作成功，无响应正文")));
    }

    private static void describeHttp(String path, PathItem.HttpMethod method, Operation operation) {
        var responses = operation.getResponses();
        responses.addApiResponse("429", error("请求过于频繁").addHeaderObject("Retry-After",
                new Header().description("再次请求前需要等待的秒数").schema(new IntegerSchema())));
        if (path.equals(SESSION + "/csrf")) return;

        boolean write = method != PathItem.HttpMethod.GET;
        var security = new SecurityRequirement();
        if (!path.equals(SESSION + "/login")) security.addList("session");
        if (write) security.addList("csrf");
        operation.setSecurity(List.of(security));
        responses.addApiResponse("401", error("登录失败或会话失效"));
        responses.addApiResponse("403", error("权限不足或 CSRF 校验失败"));
        if (path.startsWith(SESSION + "/")) return;

        responses.addApiResponse("500", error("服务暂时无法处理请求"));
        if (path.contains("/{id}")) responses.addApiResponse("404", error("对象不存在或不属于当前往来"));
        boolean original = path.endsWith("/content") || path.endsWith("/outline");
        boolean readsDocument = original || path.endsWith("/bookmark");
        if (write || original) responses.addApiResponse("400", error("请求缺失或输入无效"));
        if (readsDocument || (write && !path.endsWith("/client-errors"))) {
            responses.addApiResponse("409", error("版本、当前状态或请求键冲突"));
        }
        if (readsDocument) responses.addApiResponse("503", error("原文暂不可读"));
        if (path.endsWith("/send")) responses.addApiResponse("503", error("未配置发件邮箱"));
    }

    private static ApiResponse error(String reason) {
        return new ApiResponse().description(reason).content(new Content().addMediaType("application/json",
                new MediaType().schema(new Schema<>().$ref("#/components/schemas/ApiError"))));
    }
}
