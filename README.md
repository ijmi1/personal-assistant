# 个人学习助手

把 Markdown 和 PDF 放进资料目录，用自己的话提问，点开引用核对原文，在电脑和手机上接着读。接入个人邮箱后，可以选中来信拟回复，修改并确认后发送。

当前 MVP 面向一名用户、一个资料目录和一个可选邮箱。索引和拟稿会把资料片段或部分邮件历史提交给配置的模型服务。首次试用建议选一份可交给该服务处理的笔记。

## Docker Compose 启动

准备 Docker Compose v2.24 或更新版本。在项目根目录执行以下 PowerShell 命令。已有 `.env` 时直接编辑原文件。

```powershell
if (-not (Test-Path -LiteralPath .env)) { Copy-Item -LiteralPath .env.example -Destination .env }
```

打开 `.env`，先填好以下四项。其余选项见[环境变量示例](.env.example)。

| 变量 | 填写内容 |
|---|---|
| `ASSISTANT_PASSWORD` | 登录口令，至少 12 个字符，含大小写字母、数字和符号，最多 72 个 UTF-8 字节 |
| `ASSISTANT_DB_PASSWORD` | PostgreSQL 密码。已有数据库卷时应与原库一致 |
| `ASSISTANT_MODEL_KEY` | 模型密钥。使用其他兼容服务时同时核对地址、对话模型与嵌入模型名 |
| `ASSISTANT_DOCUMENTS_DIR` | 已存在且容器可读的宿主机资料目录，例如 `D:/学习资料` |

已有部署先核对 `COMPOSE_PROJECT_NAME` 与原项目名一致，避免切到其他数据库卷。保存配置后执行以下命令。

```powershell
docker compose up -d --build
docker compose ps
```

Compose 启动 PostgreSQL 和应用，应用自动迁移并同步资料。就绪后打开[本机网页](http://127.0.0.1:8080)，默认用户名 `learner`。若修改了端口，使用 `ASSISTANT_PORT` 对应的地址。

## 第一次使用

1. 在资料目录放入一篇 UTF-8 Markdown 笔记。进入「资料库」，等待自动同步或点「同步资料」。状态变为「可检索」后，到「问我的资料」提问。
2. 打开回答里的引用核对原文。需要记住阅读位置时，从「资料库」点「继续阅读」，等页面提示进度已保存。查看引用不会改写书签。
3. 邮箱按需[单独配置](docs/邮箱配置.md)。收信后选中来信，点「拟回复」。保留草稿不会发信。确认后到「任务记录」里的「发送记录」查看结果。

## 直接运行 JAR

按[构建与启动步骤](docs/开发指南.md#直接运行-jar)准备依赖并设置进程环境变量。JAR 用 `ASSISTANT_DOCUMENTS` 指定资料目录。

## 手机访问和常见问题

- 手机和电脑使用同一个 HTTPS 地址。通过反向代理转发到应用，将 `ASSISTANT_SECURE_COOKIE` 设为 `true`。代理需覆盖转发头，配置见[生产运维](docs/生产运维.md#访问与凭据)。
- 仅在本机 HTTP 下使用 `ASSISTANT_SECURE_COOKIE=false`。登录失败先检查用户名、口令及访问协议。
- 页面打不开时检查 [就绪探针](http://127.0.0.1:8080/actuator/health/readiness) 和 `docker compose logs app`。模型或邮箱异常时到「任务记录」选择「全部任务」，查看失败原因和资料状态。
- 发送结果待核对时暂停重发，按[核对步骤](docs/生产运维.md#发送待核对)处理。

## 架构

```mermaid
flowchart LR
    Web["Vue 网页"] -->|REST /api/v1| App["Spring Boot"]
    App --> DB["PostgreSQL + pgvector"]
    App --> Docs["Markdown / PDF 目录"]
    App --> Model["模型 API"]
    App --> Mail["IMAP / SMTP"]
```

## 项目文档

| 阅读目的 | 入口 |
|---|---|
| 理解产品目标与当前实现 | [MVP 需求](个人学习助手-MVP需求文档.md) · [开发设计](docs/MVP开发设计.md) |
| 接入 API | [任务与 HTTP](docs/api/tasks.md) · [资料与阅读](docs/api/knowledge.md) · [邮箱与发送](docs/api/mail.md) |
| 查验收证据和缺口 | [接口索引与验收矩阵](docs/接口与验收.md) · [需求与入口映射](docs/requirements-map.yaml) · [K02 本地检索评测](docs/K02检索评测.md) |
| 参与开发与运行测试 | [开发指南](docs/开发指南.md) · [工程约束](AGENTS.md) |
| 部署和故障处理 | [邮箱配置](docs/邮箱配置.md) · [生产运维、备份与恢复](docs/生产运维.md) |
| 查阅背景与候选方案 | [早期产品调研](personal-learning-agent-research.md) · [演进设想](docs/演进设想.md)。两份均为讨论稿。 |
