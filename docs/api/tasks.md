# 接入、任务进度与恢复

现行契约 · API v1、M01 与后台调度。另见[资料与阅读](knowledge.md)、[邮箱与发送](mail.md)和[验收矩阵](../接口与验收.md)。

## HTTP

登录后在应用同源地址打开 `/swagger-ui/index.html`，或下载 `/v3/api-docs`。生成的 OpenAPI 包含会话操作、业务路由、状态取值和错误结构。本文补充调用顺序、幂等和恢复规则。旧前缀 `/api` 仍可用，生成文档只收录 `/api/v1/**`。

下文和另外两份契约的业务路径均相对 `/api/v1`。示例省略通用请求头，使用缩短的 ID、摘要和虚构数据。调用时使用服务端返回的完整值。时间为带偏移量的 ISO 8601 字符串。JSON 作为请求体时发送 `Content-Type: application/json`。

### 建立会话

按顺序执行并保留服务端最新的 `JSESSIONID` Cookie。表单登录和退出由[安全过滤器](../../src/main/java/assistant/http/SessionConfig.java)处理，[OpenAPI 配置](../../src/main/java/assistant/http/ApiDocumentation.java)将这两项补入生成的契约。安全方案 `session` 表示会话 Cookie，`csrf` 表示令牌请求头，两项同时出现时都要提供。

| 顺序 | 请求 | 返回与下一步 |
|---|---|---|
| 1 | `GET /session/csrf` | 200，示例 `{"token":"示例令牌","headerName":"X-CSRF-TOKEN"}`。用返回的名称和值设置请求头。 |
| 2 | `POST /session/login` | 发送 `application/x-www-form-urlencoded` 表单，字段为 `username`、`password`，带 CSRF 头。成功 204，无正文。 |
| 3 | 再次 `GET /session/csrf` | 换用新令牌。后续 POST、PUT、PATCH、DELETE 均带此头，包括退出。 |
| 4 | `GET /session` | 200，示例 `{"username":"learner"}`。 |
| 5 | `POST /session/logout` | 204。清除本地令牌，重新登录从第 1 步开始。 |

`POST /client-errors` 仅上报 `{"kind":"navigation"}` 或 `{"kind":"render"}`。成功 204，未知类型 400。只发送类型，避免上传网址、正文或堆栈。

### 重试和限流

- 下表列出的请求需要 `Idempotency-Key` 请求头。值不可为空白，最长 128 个 Java 字符。一次用户操作生成一个键，网络超时后保持输入与键不变。
- 同一用户、操作和键复用首次成功响应。同键换输入返回 409。若已保存的对象后来发生变化，重放响应仍是原响应，需另用 GET 读取最新状态。确认发送另按[草稿 ID 和修订号](mail.md#e03)判重。
- 两套路径共用每分钟 HTTP 计数，单实例内默认已登录账户 240 次、匿名 IP 120 次、登录 IP 10 次。轮询和重试也占 HTTP 额度。
- 提问和拟稿另共享数据库中最近一分钟的新建任务额度，默认 12 个。重放原请求、合并到处理中的任务及查询不新增计数。

| 需要请求键的操作 | 方法和路径 |
|---|---|
| 同步、提问、拟稿 | `POST /index/sync`、`POST /mail/sync`、`POST /questions`、`POST /threads/{id}/drafts` |
| 保存书签 | `PUT /documents/{id}/bookmark` |
| 保存、放弃草稿 | `PATCH /drafts/{id}`、`DELETE /drafts/{id}` |

### 错误处理

业务错误的 `message` 为可读字符串。`current` 可为最新书签、最新草稿或 `null`。认证和 HTTP 限流可能只返回 `message`。根据 HTTP 状态处理，避免依赖具体文案。[业务错误处理](../../src/main/java/assistant/http/Errors.java) · [限流实现](../../src/main/java/assistant/http/ApiRateLimits.java)

| 状态 | 调用方处理 |
|---|---|
| 400 | 校验必填头、格式、长度、地址和修订号。 |
| 401 / 403 | 检查登录凭据或重新建立会话。已登录时校验 CSRF 头及令牌是否匹配当前会话。 |
| 404 | 对象不存在或关系不匹配，重新查询列表。 |
| 409 | 过时写入先比较 `current`，必要时重新 GET。请求键冲突时检查输入，确认是新操作后才换键。 |
| 429 | 按 `Retry-After` 响应头的秒数等待。HTTP 限额返回剩余窗口秒数，新建 AI 任务超限返回 60。 |
| 500 / 503 | 服务处理异常或所需资源暂不可用。先查询已受理的任务或发送记录，防止重复提交。 |

同键不同输入的 409 响应示例，带当前对象的例子见 [K04](knowledge.md#k04)。

```json
{"message":"请求键已用于不同的输入","current":null}
```

## M01

### 从受理到结果

提交普通任务得到 HTTP 202 和 `{"taskId":"t7"}`。关闭页面不取消任务。重新登录后，`GET /tasks` 返回按 `updatedAt` 倒序排列的任务数组，`GET /tasks/t7` 返回单个对象，未知 ID 返回 404。

```json
{
  "id": "t7",
  "type": "QUESTION",
  "step": "已完成",
  "status": "DONE",
  "resultType": "answer",
  "resultId": "t7",
  "error": null,
  "updatedAt": "2026-11-26T09:30:00Z"
}
```

| 字段 | 含义 |
|---|---|
| `id`、`type` | 任务号与类型，均为字符串。类型见下表。 |
| `status`、`step` | 按状态决定是否继续轮询。步骤为展示文本，重领时可能回到“开始处理”。 |
| `resultType`、`resultId` | 完成前通常为 `null`。列表型结果完成后也没有结果 ID。 |
| `error`、`updatedAt` | 失败时的原因和最近更新时间。正常状态的 `error` 为 `null`。 |

| `type` | `DONE` 时的 `resultType` | 下一次读取 |
|---|---|---|
| `INDEX` | `documents` | `GET /documents`，`resultId=null`，还需看单份资料状态 |
| `QUESTION` | `answer` | `GET /answers/{resultId}` |
| `MAIL` | `threads` | `GET /threads`，`resultId=null` |
| `DRAFT` | `draft` | `GET /drafts/{resultId}` |

**发送记录独立查询。** 确认发送的 202 正文直接是发送记录，用其 `id` 查询 `GET /sends/{id}`。不要将发送 ID 传给 `/tasks`。

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> RUNNING : 后台领取
    RUNNING --> RUNNING : 中断后重新领取
    RUNNING --> DONE : 提交结果
    RUNNING --> FAILED : 执行异常或超过领取上限
```

仅在 `QUEUED` 或 `RUNNING` 时继续轮询。`FAILED` 也会通过任务查询返回 HTTP 200，展示 `error` 后停止。排除原因后如需重新执行，发起新操作并使用新键。`DONE` 表示任务完成，回答仍可能缺少依据。

## Jobs

面向 Java 调用方。公开声明与返回记录见 [Jobs.submit、JobSpec、Accepted、TaskView](../../src/main/java/assistant/task/Jobs.java) 和 [OpenTask.query](../../src/main/java/assistant/task/OpenTask.java)。HTTP 层由 [TaskRoutes](../../src/main/java/assistant/http/TaskRoutes.java) 将单条查询的列表取首项。

- `jobs.submit(new Jobs.JobSpec("INDEX", "documents", "directory"), key)` 返回 `Jobs.Accepted`。`type` 选择处理器，`input` 为持久化输入，非空 `scope` 让同类型同范围的排队或运行中工作合并。问答不按问题文本合并。
- `openTask.query(null)` 返回最近更新优先的列表。`openTask.query(id)` 成功时返回单元素列表。查询不改任务状态。
- 任务和调度记录一起提交。任务表保存输入，调度记录使用任务 ID 和可选追踪上下文。已完成任务不会因重新查询而再执行。

### 中断边界

[JobRunner](../../src/main/java/assistant/task/JobRunner.java) 重新领取时增加执行次数，从处理器的 `prepare` 重新进入。前三次领取可执行准备，第 4 次领取报告多次中断。普通执行异常直接记为 `FAILED`，没有统一的三次自动重试。

处理中断时，已提交的收信游标和未变资料的索引可以复用。检索或模型调用可能重复。发布最终结果前校验当前执行次数和任务归属，结果与完成状态在同一事务提交。`step` 不提供逐步断点恢复。外发中断遵循 [E03](mail.md#e03)。
