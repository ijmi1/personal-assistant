# 邮箱、草稿与确认发送

现行契约 · E01～E03。路径相对 `/api/v1`。先按[HTTP 约定](tasks.md#http)建立会话，所有写请求带 CSRF 头。HTTP 结构见登录后的 `/v3/api-docs` 和 [MailRoutes](../../src/main/java/assistant/http/MailRoutes.java)。示例使用缩短的 ID 和测试地址。

| 阶段 | 响应中的标识 | 下一步 |
|---|---|---|
| [收信](#e01) | `taskId` | 轮询任务，完成后查往来 |
| [选择来信](#history) | 往来 `id` 和邮件 `id` | 指定要回复的来信 |
| [拟稿](#e02) | `taskId` | 任务完成后用 `resultId` 读取草稿 |
| 保存和预览 | 草稿 `id`、`revision` | 核对最新修订的全部外发内容 |
| [确认发送](#e03) | 发送记录 `id` | 查 `/sends/{id}`，不要轮询 `/tasks/{id}` |

## E01

`POST /mail/sync` 带 `Idempotency-Key`，无需正文。成功受理返回 202 和 `{"taskId":"t3"}`。缺少 IMAP 主机、用户名或凭据时手动请求返回 400。配置齐全后还有[后台定时收信](../邮箱配置.md)。

- 同一账户已有排队或运行中的收信任务时复用任务。同步只读取 `INBOX`。不会自动拟稿、创建草稿或发送邮件。
- 每封信的入库和游标推进同事务提交。按账户、文件夹、UIDVALIDITY 和 UID 识别投递。游标代际变化时重扫，有 Message-ID 时结合内容指纹去重，缺失时按跨代际指纹核对。
- 通过 `In-Reply-To`、`References` 查找能唯一指向已有往来的标识。仅主题相同不会合并。认证或读取中断时查看任务错误，后续同步从已保存的游标继续。

Java 入口 [SyncMailbox.sync](../../src/main/java/assistant/mail/SyncMailbox.java) 的调用为 `syncMailbox.sync(key)`，账户来自部署配置，返回 `Jobs.Accepted`。

## History

`GET /threads` 按更新时间倒序返回往来摘要。`messageCount` 包含已记录的外发邮件，`latestMessageId` 指最近一封**来信**的内部 ID。

```json
[{"id":"h1","subject":"滑动窗口","updatedAt":"2026-11-26T09:21:00Z","messageCount":2,"latestMessageId":"m2"}]
```

`GET /threads/h1?through=m2` 按入库顺序读取截至 m2 的历史，包含 m2。省略 `through` 读取完整往来。未知往来、邮件不存在或不属于该往来返回 404。

```json
{
  "id":"h1",
  "subject":"滑动窗口",
  "messages":[
    {"id":"m1","headerId":"<first@example.test>","sender":"classmate@example.test",
     "replyTo":["classmate@example.test"],"subject":"滑动窗口","body":"我们约定用 Java。",
     "sentAt":"2026-11-26T09:00:00Z","direction":"IN"},
    {"id":"m2","headerId":"<second@example.test>","sender":"classmate@example.test",
     "replyTo":["classmate@example.test"],"subject":"Re: 滑动窗口","body":"为什么要用 while？",
     "sentAt":"2026-11-26T09:20:00Z","direction":"IN"}
  ]
}
```

`direction` 为 `IN` 或 `OUT`。`headerId` 是可为空的邮件头 Message-ID，不能代替业务 `id`。来信正文是提取的文本，不包含来信附件。Java 调用 `threads.history(threadId, through)` 返回 [Threads.History](../../src/main/java/assistant/mail/Threads.java)，读取全部传 `null`。

## E02

### 由来信生成草稿

`POST /threads/h1/drafts` 带 `Idempotency-Key`，请求体 `{"messageId":"m2"}`。选中外发邮件或传空 ID 返回 400。成功返回 202 和 `{"taskId":"t8"}`。同键重试或同一来信已有活动拟稿任务时复用任务。任务结束后用新键可另建草稿。

后台按选中来信截取历史，在上下文预算内最多取最近 20 封，并用来信主题和正文检索最多 5 个资料片段。缺少资料仍可生成带 `evidenceGap` 提示的草稿。依赖服务异常需查看[任务失败原因](tasks.md#m01)。完成时 `resultType=draft`，下例假设 `resultId=d7`。

### 编辑、预览和放弃

| 请求 | 请求键与正文 | 成功结果 |
|---|---|---|
| `GET /drafts/d7` | 无 | 200，当前草稿，首次生成时 `revision=1` |
| `PATCH /drafts/d7` | 需要键，提供当前 `revision` 和完整 `content` | 200，新修订的草稿，修订号加 1 |
| `DELETE /drafts/d7` | 需要键，例如 `{"revision":2}` | 200，返回 `DISCARDED` 草稿，保留记录 |

**PATCH 会替换整份外发内容。** 漏传地址数组或附件数组会将对应项置空。下面将修订 1 编辑成修订 2，并上传一个 3 字节附件。

```json
{
  "revision":1,
  "content":{
    "to":["classmate@example.test"],"cc":[],"bcc":[],
    "subject":"Re: 滑动窗口","body":"Java 中用 while 反复收缩，直到窗口满足约束。",
    "attachments":[{"name":"example.txt","base64":"AQID"}]
  }
}
```

保存响应与重新预览使用相同结构。跨设备继续编辑时，先读最新版本。`citationIds` 用于[核对原文](knowledge.md#k03)。`newIncoming=true` 表示选中来信之后又有新来信，已保存正文仍保留。

```json
{
  "id":"d7","threadId":"h1","messageId":"m2","revision":2,"status":"EDITABLE",
  "content":{
    "to":["classmate@example.test"],"cc":[],"bcc":[],
    "subject":"Re: 滑动窗口","body":"Java 中用 while 反复收缩，直到窗口满足约束。",
    "attachments":[{"name":"example.txt","size":3}]
  },
  "citationIds":["c1"],"evidenceGap":false,"newIncoming":false,
  "updatedAt":"2026-11-26T09:32:00Z"
}
```

| 字段 | 输入限制 |
|---|---|
| `to`、`cc`、`bcc` | 每栏最多 50 个地址，每项最长 320 个字符。可暂存空列表，确认时三栏合计至少一个收件人。 |
| `subject`、`body` | 均需提供字符串。主题最多 998 个字符，不含控制字符。正文最多 100,000 个字符，控制字符仅允许换行、回车和制表符。 |
| `attachments` | 最多 10 项，解码后合计最多 8 MiB。文件名非空白，最多 240 个字符，不能含路径分隔符、控制字符或等于 `.`、`..`。 |
| 新附件与保留附件 | 新文件用 `name` 和标准 `base64`。保留上例首项传 `{"name":"example.txt","index":0}`，索引从当前修订的 0 开始，名称须一致，不同时传 `base64`。省略某项即移除。 |

草稿的 `EDITABLE` 允许保存、放弃或确认。`REVISABLE` 允许保存新修订或放弃。`LOCKED` 和 `DISCARDED` 不可继续编辑。保存和放弃均不发信。同键重试复用原结果，重复放弃同一已放弃修订也可读回其状态。过时或不可编辑时返回 409，`current` 包含服务器草稿，需比较后再操作。

Java 调用见 [ReplyDraft.manage](../../src/main/java/assistant/draft/ReplyDraft.java)。例如 `replyDraft.manage(owner, new ReplyDraft.Preview(id))`。入口声明返回 `Object`，`Generate` 分支返回 `Jobs.Accepted`，`Preview`、`Save`、`Discard` 分支返回 [Drafts.View](../../src/main/java/assistant/draft/Drafts.java)。输入结构与限制见 [Outbound](../../src/main/java/assistant/draft/Outbound.java)。

## E03

### 确认眼前这一版

先 GET 最新草稿并展示所有收件人、主题、正文与附件清单。用户确认后才调用 `POST /drafts/d7/send`，正文 `{"revision":2}`。此请求无需 `Idempotency-Key`。未配置发件地址可返回 503，过时且从未提交的修订或已放弃的草稿返回 409。

首次确认锁定该修订，冻结发件人、外发内容及附件字节，生成 Message-ID 和唯一发送记录。内部引文、证据提示不会作为独立字段发出，仍需核对正文。成功返回 202，示例为首次受理时的状态。

```json
{
  "id":"s1","draftId":"d7","revision":2,"status":"QUEUED",
  "error":null,"updatedAt":"2026-11-26T09:33:00Z"
}
```

同一草稿 ID 和修订重复确认会返回已有发送记录及其当前状态。响应丢失时先查 `GET /sends?draftId=d7`，按修订号核对。`GET /sends` 返回全部记录，列表按最近更新时间倒序。`GET /sends/s1` 返回单条，未知编号返回 404。

### 发送状态与恢复

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> SENDING : 后台取得发送权
    SENDING --> SENT : SMTP 调用成功
    SENDING --> FAILED : 构建失败或明确拒绝
    SENDING --> VERIFY : 中断或结果不明或部分接受
    VERIFY --> SENT : 非部分接受且查到已发送副本
```

| 状态 | 调用方处理 |
|---|---|
| `QUEUED`、`SENDING` | 已排队或已取得发送权，继续查询原记录。202 只表示已受理。 |
| `SENT` | SMTP 调用成功或已核对到发件副本。需要确认最终送达时另查收件端。 |
| `FAILED` | 构建失败、认证失败或明确拒收。查看 `error`，原草稿转为 `REVISABLE`。保存新修订并重新预览后才能再次发送。 |
| `VERIFY` | 结果待核对，暂停重发，草稿保持锁定。再次确认同一修订不会创建新发送。 |

[后台核对](../../src/main/java/assistant/delivery/DeliveryWorker.java) 默认每 120 秒处理最早更新的至多 50 条非部分接受的 `VERIFY` 记录。仅在配置 [IMAP 已发送文件夹](../邮箱配置.md#核对与联调)且找到完全相同的 Message-ID 时通过此途径转为 `SENT`。无副本、配置缺失或查询失败时保留待核对。

**部分收件人已接受的记录跳过自动核对。** 新记录的 `error` 提示向服务商逐个核对，旧记录可能只提示“待核对”。调用方应显示该提示并保持暂停重发，避免解析文案推断结果。HTTP 发送视图没有 `partial` 和 `message_id`，需要进一步确认时按[运维步骤](../生产运维.md#发送待核对)核实。现有 API 不提供强制重投或人工改判。

Java 调用 `sendDraft.confirm(draftId, reviewed)` 返回 [SendDraft.View](../../src/main/java/assistant/delivery/SendDraft.java)，`reviewed` 为本次核对过的正整数修订号。
