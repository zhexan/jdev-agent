# AGENTS.md —— jdev-agent 工程约束与协作规则

> **本文件定位**：在本项目工作的 AI 编码代理必须先读的约束清单——命令、版本硬约束、装配边界、代码规范、不可回退的配置。
> **配套文档**：面向人的使用说明与机制讲解见 [README.md](README.md)；目录总览见上级目录的 [README.md](../README.md)。
> **上级写作规范**：本仓库的文档与注释写作遵循 zhexan 写作宪法——由 `tech-notes-writing` 技能的 `references/写作宪法.md` 承载（本仓库不属笔记库，按该技能 Step 0b 以宪法作仓库外兜底权威源）。
> **运行基线**：Windows 11 + JDK 17.0.13（Zulu）+ Maven 3.9.12；Spring Boot 4.1.1 / Spring AI 2.0.1。本地模型运行时：llama.cpp（`llama-server`，预编译包）。前端：Node 22.23.2 + npm 11.20.0（Vue 3.5 / Vite 8），位于 `../web/`（独立工程）。
>
> 作者：zhexan
> 本文档最近更新：2026-11-27（项目拆分：从原 AgentDev 单体独立出来，采用**单 Agent 简化形态**——不带 Registry / AgentSpec 框架层；执行外部进程的工具安全规范由原工程迁入 §5.1）。

**项目**：jdev-agent —— Java 开发助手 Agent，单 Agent 简化形态（Spring AI 2.0）。
**当前状态**：`mvn compile` BUILD SUCCESS；`mvn spring-boot:run` 启动后 `/actuator/health` 返回 `UP`（端口 8082）。

---

## 1. 命令

开发环境为 **Windows + PowerShell**，命令须按 PowerShell 语法给出。

```powershell
# 编译（最快的正确性验证，务必在交付前执行）
mvn -B compile

# 离线编译（依赖已缓存时更快；注意 spring-boot:run 不能用 -o，它需要 runtime 依赖）
mvn -B -o compile

# 启动（默认 profile = llamacpp，本地 llama.cpp；端口 8082）
mvn -B spring-boot:run

# 指定 provider 启动（PowerShell 中 -D 参数必须整体加引号）
mvn -B spring-boot:run "-Dspring-boot.run.profiles=compat"
mvn -B spring-boot:run "-Dspring-boot.run.profiles=openai"

# 默认 profile 依赖的本地模型服务（另开一个终端执行，前台常驻、不返回提示符；
# 与 bill-agent 共用同一个 llama-server 实例即可）
llama-server -hf unsloth/Qwen3-8B-GGUF:Q4_K_M --jinja -c 16384 --port 8081

# 清理构建产物
mvn clean
```

**端口分配**：8080 = bill-agent，8081 = llama-server，8082 = 本项目。三者可同时在线。

HTTP 验证用 `curl.exe`，**不要用 `curl`**——PowerShell 里它是 `Invoke-WebRequest` 的别名，参数语法不兼容。

```powershell
curl.exe "http://localhost:8082/actuator/health"

# 带中文的查询参数必须 URL 编码：Tomcat 对请求行里的非 ASCII 字节直接回 400
curl.exe -G "http://localhost:8082/agent/jdev/chat" --data-urlencode "message=String.join 的签名是什么" --data-urlencode "conversationId=u1"
curl.exe -G -N "http://localhost:8082/agent/jdev/stream" --data-urlencode "message=介绍一下 sealed class" --data-urlencode "conversationId=u1"
```

不碰模型也能验证路由是否已注册：**故意缺一个必填参数**，应立即回 400（参数解析先于方法体执行）。如果回 404 说明映射本身没建起来。

后台启动应用后，验证完毕须终止进程释放 8082 端口（`Stop-Process -Id <PID>`，PID 见启动日志）。

---

## 2. 版本约束（不得随意变更）

| 组件 | 版本 | 硬约束 |
|---|---|---|
| Spring Boot parent | 4.1.1 | Spring AI 2.0.x **仅支持 Boot 4.0.x / 4.1.x** |
| Spring AI BOM | 2.0.1 | 所有 `spring-ai-*` 依赖版本由 BOM 管理，**子依赖不写 `<version>`** |
| `java.version` | 17 | Boot 4 最低要求 |

Boot 4 起 starter 已重组命名：web 用 **`spring-boot-starter-webmvc`**（不是 `spring-boot-starter-web`）。

Spring AI 2.0 起配置属性已**扁平化**：`spring.ai.<provider>.chat.model`（不是 1.x 的 `chat.options.model`）。

OpenAI 兼容端点的 base-url **必须带尾部 `/v1`**（与 Spring AI 1.x 的说法相反）：2.0.1 的 openai 模块换成了 OpenAI 官方 Java SDK，只往后拼 `/chat/completions`。漏掉 `/v1` 的症状是 404 或 403。完整论证见 `../bill-agent/AGENTS.md` §5.6——两个项目共用同一条结论。

---

## 3. 装配边界（本项目与 bill-agent 的形态分界）

本项目是**单 Agent 简化形态**，与姊妹项目 `../bill-agent/`（多 Agent 参考实现）对照着维护：

- **允许**：`JdevConfiguration#jdevChatClient` 把 `ChatClient.Builder` 直接写进单例 `@Bean` 方法参数。builder 是 prototype 作用域、单例方法参数只解析一次，但本项目只 build **一个** ChatClient，解析一次恰好正确。
- **禁止**：往本项目加第二个 ChatClient。需求出现的那天，整体迁移到 bill-agent 的形态（`ObjectProvider<ChatClient.Builder>` + `AgentSpec` + `AgentRegistry`），**不要**用 `@Qualifier` 打补丁——那是在给错误的抽象结构续命。
- **记忆键**就是 `conversationId` 本身，不加 agentId 前缀：本项目只有一个 Agent 消费 `ChatMemory`，conversationId 已是完整分区依据。bill-agent 必须拼前缀是因为两个 Agent 共用一个 ChatMemory 实例。两条规则不矛盾——前提变了。
- **路径**保持 `/agent/jdev/**` 字面量，不缩成 `/chat`：前端对两个后端使用同一套 URL 拼装规则（`代理前缀 + /agent/<id>/chat|stream`），同构让前端不需要按后端写两套路径逻辑。
- `chat` 与 `stream` **都必须**传 `conversationId`：记忆 advisor 对空值直接 `Assert.notNull`，异常发生在 Reactor 线程上，前端只会看到一条 `Aggregation Error`。

---

## 4. 代码规范（硬性）

1. **署名**：一律 `@author zhexan`，**不写真实姓名、不写邮箱**；**只加在类型上**，且必须是最后一个块标签。`pom.xml` 的 `<developers>` 已声明 zhexan，**勿删**。
2. **编码**：所有文件 UTF-8。注释与文档使用中文。
3. **注释密度**：与现有代码保持一致——本项目是**学习骨架**，注释承担教学职责，需解释「为什么这样设计」和「不这样会怎样」。
4. **`@Tool` 方法所在类必须是 Spring bean**（`@Component`）；`description` 要写清「做什么 + 什么时候用」；`@ToolParam` 的 `required` 必须准确——标为必填会强迫模型给值，它无从得知时就会**编造**。
5. 不得硬编码任何密钥、令牌、密码。凭据一律走 `${ENV_VAR:占位默认值}` 或 `.env`（已被 `.gitignore` 忽略）。
6. **文档写作**遵循 zhexan 写作宪法：不用「坑」字标签、不写「实测」类过程性标注、反例行必须注释掉、无评价性赘语、清单用代码块对照才用表格、文档开头有导读块。
7. **前端（`../web/`）**：`<script setup>` + Composition API；除 `MarkdownBody.vue`（DOMPurify 消毒后渲染 assistant 消息）外**禁用 `v-html`**；组件里不写 `fetch`，HTTP 细节在 `composables/useAgent.js`。

---

## 5. 必须遵守的约束与易错点

### 5.1 工具执行外部进程必须三层收窄（由原工程迁入，本项目是权威落点）

`JdkApiTools#describeType` 会启动 `javap`，参数由模型给出、模型又可能被用户输入诱导——这是本项目真正的注入面。任何执行外部进程的 `@Tool` 必须同时满足：

1. **可执行文件路径固定**：取 `java.home` 或配置项 `agent.jdev.jdk-home`，绝不接受外部传入的路径；
2. **`ProcessBuilder` 用参数数组形式**，不经 shell，`& | ; >` 即使传进来也无特殊含义；
3. **参数加白名单正则**（`FQCN`），且首字符不能是 `-`——第 3 层防的是**参数注入**（`-version` 会被当成选项），不是 shell 注入，光靠第 2 层防不住。

另两条同样硬性：

- **工具全程返回 `String` 不抛异常**：返回值回喂模型，写清「哪里不对、怎么改」能让模型自纠重试；抛异常则中断对话、用户只见 500、模型什么也学不到。
- **子进程 stdout/stderr 都要在 `waitFor` 之前读完**：只读一个而另一个填满管道缓冲区会互相等成死锁。
- 本地化命令要固定 ASCII 输出：javap 的中文错误消息是 GBK，加 `-J-Duser.language=en` 比猜编码可靠。

### 5.2 src.zip 的条目带模块前缀，必须建索引不能拼路径

JDK 9 后 src.zip 条目形如 `java.base/java/lang/String.java`，模块名**因发行版而异**。`JdkApiTools` 懒加载建了一个 `java/lang/String.java → 全条目名` 的索引。改这个类时不要退回"硬编码 `java.base/` 前缀"的写法——问到 `java.sql.Connection` 就废了。

### 5.3 全模态开关与重试压缩不得删

与 bill-agent 共用同一套配置纪律：`spring.ai.model.*` 全部 `none`（防 openai starter 的其他模态因缺 key 阻断启动）、`spring.ai.retry` 压到 3 次 / 1s / ×2 / 上限 4s（默认退避累计约 19 分钟）。完整论证见 `../bill-agent/AGENTS.md` §5.1 / §5.9。

---

## 6. 依赖与产物管理

1. **不要擅自新增依赖**。动手前须先向用户说明要加什么、为什么。
2. **不要提交 `target/`**——已被 `.gitignore` 忽略。
3. 临时文件统一放项目根目录的 `tmp/`，不要散落。
4. 镜像为 aliyunmaven。首次构建需联网，`spring-boot:run` **不要加 `-o`**。

---

## 7. 交付前自检清单

- [ ] `mvn -B compile` 通过
- [ ] 新建 Java 文件的类型级 Javadoc 含 `@author zhexan`，且位于所有 `@param` / `@return` / `@throws` 之后
- [ ] 未硬编码任何凭据
- [ ] 未删除 §5.3 的防护性配置
- [ ] 改动 `JdkApiTools` 时：三层收窄未被削弱，工具仍全程返回 `String` 不抛异常
- [ ] 若改动了 `../web/`，已执行 `npm run build` 并确认无报错
- [ ] 后台启动的验证进程已终止，8082 端口已释放
- [ ] 文件为 UTF-8 编码

---

## 8. AI 输出粒度与碎片分流

与 `../bill-agent/AGENTS.md` §10 完全一致：学习类请求的默认输出粒度是**修改 + 命令 + 预期输出**；只有作者明确要求才写文档；项目特定知识留在本项目，通用碎片记入笔记仓库对应子库的 `读码拾遗.md`。
