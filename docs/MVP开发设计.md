# 个人学习助手 · MVP 开发设计

现行实现 · 对应[需求基线 v0.4](../个人学习助手-MVP需求文档.md)。本页说明模块如何协作及故障边界。具体文件和入口见[需求映射表](requirements-map.yaml)，已写的断言与缺口见[验收矩阵](接口与验收.md)。

## 部署与数据流

单用户、单实例。Vue 3 和 TypeScript 网页由 Vite 构建，打包进 Java 21 的 Spring Boot 应用。电脑和手机访问同一服务，共享数据库中的书签、任务和已保存草稿。会话和 CSRF 由 Spring Security 校验。生产部署经 HTTPS 代理访问。

```mermaid
flowchart LR
    UI["电脑或手机浏览器"] --> HTTP["Spring MVC /api/v1"]
    HTTP --> Read["资料、阅读、往来与状态查询"]
    HTTP --> Write["提交任务、保存修订或确认发送"]
    Timer["定时同步"] --> Write
    Write --> DB[("PostgreSQL + pgvector")]
    Read --> DB
    DB --> Worker["db-scheduler 后台执行"]
    Worker --> DB
    Worker --> Files["只读资料目录"]
    Read --> Files
    Worker --> Model["嵌入与对话模型"]
    Worker --> Inbox["IMAP 收件箱"]
    Worker --> SMTP["SMTP 发信"]
    Check["定时核对"] --> Sent["IMAP 已发送文件夹"]
    Check --> DB
```

选择模块化单体便于个人部署。任务调度和业务状态共用 PostgreSQL，提交任务时可以在一个事务内同时写入调度记录。MyBatis-Plus 用于任务表，其他业务查询也通过 [Store](../src/main/java/assistant/common/Store.java) 使用 JDBC。pgvector 与原文版本、片段元数据放在同一库，检索时可同时过滤版本和状态。

## 模块边界

| 需求 | 负责的模块 | 关键约束 |
|---|---|---|
| [K01](api/knowledge.md#k01) | `knowledge` 发现资料、提取和发布索引 | 完整扫描后确认删除。识别到变化后旧片段退出检索。 |
| [K02](api/knowledge.md#k02) | `knowledge` 生成回答并保存引用 | 只保存指向本次候选片段的引用。无可用依据时保留缺口标记。 |
| [K03](api/knowledge.md#k03)、[K04](api/knowledge.md#k04) | `reader` 解析引用和管理书签 | 引用预览只读。主动阅读按用户、资料和修订号写入。 |
| [E01](api/mail.md#e01) | `mail` 收信、去重和组织往来 | 来信与游标逐封提交。收信不触发拟稿。 |
| [E02](api/mail.md#e02) | `draft` 生成、编辑和放弃草稿 | 只根据用户选定的来信拟稿。附件字节随草稿保存，后续新信不覆盖手工编辑。 |
| [E03](api/mail.md#e03) | `delivery` 确认、发送与核对 | 锁定核对过的修订，每份草稿的每个修订最多一条发送记录。 |
| [M01](api/tasks.md#m01) | `task` 调度、记录进度和查询 | 页面退出不取消已提交任务。任务恢复和发送恢复各自处理。 |

HTTP 路由和定时器调用业务入口。跨模块能力由所属模块公开。例如拟稿读取 [Threads.history](api/mail.md#history) 并调用 [Retrieval.search](api/knowledge.md#retrieval)，无需另建问答任务。问答通过同一模块的 `searchForQuestion` 选择针对问题的排名策略。C01 由网页依次调用已有入口，复用各步骤的结果。

## 关键决策与限制

### 原文、索引与续读

[SourceFiles](../src/main/java/assistant/knowledge/SourceFiles.java) 校验资料真实路径。Markdown 按顶层区块保留标题路径，PDFBox 按物理页取文。网页分别用 markdown-it 和 PDF.js 显示原文。引用保留版本、摘文和邻文，书签另存相对位置。版本变化后，唯一匹配才自动定位。

[索引任务](../src/main/java/assistant/knowledge/IndexJob.java)逐份检查目标版本，发布前再次读取文件比对摘要，在事务内写片段和状态。检索合并中文双字词项、英文标识等关键词排名与向量排名。Caffeine 只缓存查询向量，检索仍读取数据库的有效片段。

K02 的[本地评测](K02检索评测.md)表明，等权融合会让只碰巧匹配少量词项的片段挤掉相关段落。问答对已校准的 BGE 中文小模型收紧向量距离上限，按查询词覆盖率调节关键词分数。其他嵌入模型的距离分布可能不同，邮件上下文也比问题长，默认沿用原排名。只切换排名策略不改变向量和切分方式，无需重建索引。

嵌入服务地址、模型名及 `ASSISTANT_EMBEDDING_PROFILE` 参与配置摘要。更换配置后需同步资料，直到新配置与已发布索引一致。切换期间查询可能提示索引尚未就绪，没有无中断切换保证。

### 后台任务与外发

[任务执行器](../src/main/java/assistant/task/JobRunner.java)将准备工作与最终结果提交分开。中断重领时从准备阶段重新进入，可利用已提交的游标和有效索引，模型请求可能重复。结果发布前核对执行归属。队列可携带 W3C 追踪上下文，也兼容无上下文的旧任务。

[确认发送](../src/main/java/assistant/delivery/SendDraft.java)在一个事务中锁定草稿、写入外发快照和 Message-ID、安排一次调度。后台先把记录从 `QUEUED` 改到 `SENDING`，再访问 SMTP。数据库事务无法包含邮件服务商的接收动作。结果不明时暂停重发，部分接受需[人工核对](生产运维.md#发送待核对)。

### 数据离开主机的范围

- 原文件留在资料目录，数据库另存提取片段、向量、引用、来信文本、草稿和发送快照。恢复时需要[配套备份](生产运维.md#备份)。
- 索引会将资料片段提交给配置的嵌入服务。提问和拟稿也可能提交问题或来信文本。对话模型可接收召回片段，拟稿时还会接收截取的邮件历史。接入外部模型前应确认这些数据可交由该服务处理。
- 外发使用确认时冻结的地址、主题、正文及附件。内部引用单独保存，用户仍需检查模型生成的正文是否包含不宜外发的信息。

部署依赖见 [Compose](../compose.yaml)。尚未采用的技术方案与评估条件见[演进设想](演进设想.md)。
