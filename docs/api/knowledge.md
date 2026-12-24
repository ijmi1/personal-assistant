# 资料、问答与阅读

现行契约 · K01～K04。路径相对 `/api/v1`。先按[HTTP 约定](tasks.md#http)登录并设置请求头。两个 POST 和书签 PUT 都需要 `Idempotency-Key`。HTTP 结构见登录后的 `/v3/api-docs` 和 [KnowledgeRoutes](../../src/main/java/assistant/http/KnowledgeRoutes.java)。

## K01

### 同步目录

`POST /index/sync` 无需正文，返回 202 和 `{"taskId":"t1"}`。同目录已有排队或运行中的扫描时会合并。后台默认每 60 秒尝试提交一次，间隔由 `ASSISTANT_INDEX_MS` 控制。按[任务契约](tasks.md#m01)查询，完成后读取 `GET /documents`。

目录递归扫描 `.md`、`.markdown` 和 `.pdf`，扩展名不区分大小写。Markdown 用 UTF-8，单份文件最多 64 MiB。目录无法访问或遍历中断时，任务失败，不据此删除已收录资料。完整扫描后发现路径缺失才标记删除。改名时按文件摘要匹配，只有新旧两侧都唯一时才沿用原 ID。

### 资料列表

返回按相对路径排序的数组。`name` 只有文件名，打开文件用 `id`。`kind` 为 `MARKDOWN` 或 `PDF`。`version` 是文件内容的 SHA-256 摘要，读取失败时可为 `null`。`updatedAt` 是资料记录的更新时间。

```json
[
  {
    "id": "d1",
    "name": "练习册.pdf",
    "kind": "PDF",
    "version": "v1",
    "status": "READY",
    "reason": null,
    "updatedAt": "2026-11-26T09:20:00Z"
  }
]
```

| `status` | 解释与处理 |
|---|---|
| `INDEXING` | 正在建立索引或原文在处理时变化。旧片段退出检索，必要时重新同步。 |
| `READY` | 已建立该版索引。检索还要求当前嵌入配置与已发布索引匹配。 |
| `UNSEARCHABLE` | 未提取到文字。扫描版 PDF 可打开原文，当前无 OCR。 |
| `FAILED` | 查看 `reason`。检查可读性、文件大小、编码、格式或嵌入服务。 |
| `DELETED` | 从列表移除。查询旧引用时仍可能在 `document.status` 中看到。 |

同步任务与单份资料的状态分别判断。损坏的 PDF 可以在任务完成时保留文件级失败。原文在建索引期间改变、嵌入服务失败等情况可能使本轮任务失败，已处理文件的状态仍可查看。

Java 入口见 [SyncDocuments.sync](../../src/main/java/assistant/knowledge/SyncDocuments.java)。`syncDocuments.sync(key)` 返回 `Jobs.Accepted`，目录由部署配置指定。

## K02

`POST /questions` 提交问题。`question` 必须非空白，原输入最多 4,000 个 Java 字符，去首尾空白后提交任务。相同请求键和相同处理后输入复用任务，换输入返回 409。

```json
{"question":"滑动窗口为什么需要反复收缩？"}
```

收到 202 和 `{"taskId":"t7"}` 后轮询 `GET /tasks/t7`。当 `status=DONE` 且 `resultType=answer` 时，使用 `resultId` 调用 `GET /answers/t7`。以下为一次有依据的回答示例。

```json
{
  "id": "t7",
  "question": "滑动窗口为什么需要反复收缩？",
  "claims": [
    {"text":"收缩一次后窗口仍可能超限，需要反复收缩直到重新满足约束。","citationIds":["c1"]}
  ],
  "gap": false
}
```

- `claims` 是结论数组。每项用 `citationIds` 打开一条或多条[引用](#k03)。只有本次候选范围内的引用编号可保存。是否真正支持结论仍需核对原文。
- `gap=true` 提示依据有缺口，可与部分有效结论共存。零命中时返回空 `claims` 和 `gap=true`。检索或模型调用失败时查看任务的 `error`，不要把服务失败解释成资料没有答案。
- 未知回答 ID 返回 404。Java 入口 [AnswerQuestion.answer](../../src/main/java/assistant/knowledge/AnswerQuestion.java) 的调用示例为 `answerQuestion.answer(question, key)`，返回 `Jobs.Accepted`。

## Retrieval

[Retrieval](../../src/main/java/assistant/knowledge/Retrieval.java) 提供以下 Java 查询，返回按排名排序的 `List<Retrieval.Evidence>`。上限传 5 时最多返回五项。每项含 `documentId`、`version`、片段序号 `fragment`、`anchor`、摘文 `excerpt` 和用于消歧的 `context`。

| 调用 | 用途 |
|---|---|
| `retrieval.searchForQuestion("窗口收缩", 5)` | K02 问答。按模型及配置选择融合策略。BGE 中文小模型的校准策略只保留余弦距离不超过 0.50 的向量候选，按查询词覆盖率给关键词加权，向量权重为 0.5。 |
| `retrieval.search("窗口收缩", 5)` | E02 拟稿及原混合基线，余弦距离上限 0.72，两路等权。 |
| `retrieval.searchKeywords("窗口收缩", 5)` | 评测的关键词基线，关闭向量分支，不调用查询嵌入模型。 |

只检索当前有效版本。无命中返回空列表，空白输入或非正上限产生 400 类业务错误，索引配置不匹配或嵌入模型不可用时可产生 503 类业务错误。此调用可请求嵌入服务并缓存查询向量，不写书签或生成回答。

三种查询共用版本过滤和索引就绪检查。距离上限只约束向量分支，关键词命中仍可进入候选。候选需要进一步核对，不能据此断定资料足以回答。策略切换不改变 HTTP 结构、请求键或已保存回答。

## K03

### 从引用打开原文

`GET /citations/c1` 返回 200 和定位结果。`document` 沿用 [K01](#k01) 的资料对象。下例中的摘文定位到 PDF 的第 3 页。

```json
{
  "document": {
    "id":"d1","name":"练习册.pdf","kind":"PDF","version":"v1",
    "status":"READY","reason":null,"updatedAt":"2026-11-26T09:20:00Z"
  },
  "anchor":{"page":3,"heading":null,"paragraph":null},
  "excerpt":"滑动窗口需要 while 反复收缩左边界，直到窗口重新满足约束。",
  "changed":false,
  "reason":null
}
```

1. 未知引用返回 404。引用存在时先检查 `anchor`。若为 `null`，展示 `reason`，可能是文件删除、内容变化、无法读取、未找到原段或存在多处匹配。
2. `changed=true` 时提示版本变化。改版后先找唯一摘文，重复出现时再用邻文消歧。只有能唯一定位时才跳转。预览不写书签。
3. 使用返回的资料 ID 和版本读取下表中的内容。原文变化返回 409 时重查引用或同步，文件消失可返回 404，暂时不可读可返回 503。

| 读取路径 | 返回 |
|---|---|
| `GET /documents/d1/content?version=v1` | PDF 为 `application/pdf`，Markdown 为 UTF-8 的 `text/plain`，均为原文件内容。 |
| `GET /documents/d2/outline?version=v2` | Markdown 区块数组。每项含 `anchor`、提取文本 `text` 和原始区块 `markdown`。请求 PDF 目录返回 400。 |

PDF 的 `page` 是从 1 起算的物理页。Markdown 的 `paragraph` 是从 1 起算的顶层区块序号，标题也占序号，`heading` 是标题路径数组，例如 `{"page":null,"heading":["Java"],"paragraph":2}`。书签写入应沿用目录返回的完整锚点。

Java 入口 [OpenCitation.open](../../src/main/java/assistant/reader/OpenCitation.java) 通过 `openCitation.open(citationId)` 返回 `OpenCitation.View`。

## K04

`GET /documents/d1/bookmark` 读取当前用户的书签。首次读取位于起点，`revision=0`。Markdown 首次读取或改版后回到起点时，返回首个区块的完整锚点，可直接用于保存。若读取定位所需的原文时发现版本已变化，返回 409，先同步资料再重读书签。

写入前用当前资料版本、锚点和已读到的书签修订号构造请求。`ratio` 为页内或区块内的相对位置，取值 0 到 1，含端点。

`PUT /documents/d1/bookmark` 请求示例，将 PDF 第 8 页中部保存为下一修订。

```json
{"version":"v1","anchor":{"page":8,"heading":null,"paragraph":null},"ratio":0.5,"revision":2}
```

成功返回 200。GET 与 PUT 成功正文使用同一结构。

```json
{"version":"v1","anchor":{"page":8,"heading":null,"paragraph":null},"ratio":0.5,"revision":3,"notice":null}
```

同键同输入重试返回原保存结果。若另一台设备仍拿修订 2 用新键写入，会收到 409。先展示冲突并读取 `current`，避免用迟到的写入自动覆盖修订 3。

```json
{
  "message":"书签或资料版本已更新",
  "current":{"version":"v1","anchor":{"page":8,"heading":null,"paragraph":null},"ratio":0.5,"revision":3,"notice":null}
}
```

锚点超出原文或比例非法返回 400。资料改版后读取书签会尝试用原文和邻文重新定位。匹配成功保留比例，失败回到起点并通过 `notice` 提示重新选择。读取本身不增加修订号。

Java 入口见 [ReadingPosition.access](../../src/main/java/assistant/reader/ReadingPosition.java)。读取用 `readingPosition.access(owner, id, null, null)`，写入用 `readingPosition.access(owner, id, command, key)`，均返回 `ReadingPosition.Bookmark`。
