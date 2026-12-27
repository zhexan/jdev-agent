# jdev-agent —— Java 开发助手 Agent

> **本文档定位**：jdev-agent 工程的使用说明与学习导读——讲清「怎么跑起来」与「为什么这样设计」。
> **配套文档**：面向 AI 编码代理的约束清单见 [AGENTS.md](AGENTS.md)；。
> **适用读者**：有 Java / Spring 基础、准备系统学习 Agent 开发的实践者。
> **运行基线**：Windows 11 + JDK 17.0.13（Zulu）+ Maven 3.9.12；Spring Boot 4.1.1 / Spring AI 2.0.1。前端：Node 22.23.2 + npm 11.20.0（Vue 3.5 / Vite 8），独立工程位于 `../web/`。
>
> 作者：zhexan

一个演示「工具调用 + 对话记忆 + 流式输出」的单 Agent 工程：Java 开发助手。它的核心纪律是**把 JDK API 的权威性从模型的记忆换成正在运行的这个 JDK 自己**——模型对 JDK API 的记忆是多个版本的混合物，且天生倾向于补出一个"看起来合理"的方法名；本项目的两个工具让「这个 JDK 里到底有什么」有唯一答案。

**本项目在拆分中的定位是「单 Agent 简化形态」**：只有一个 Agent 时，`AgentSpec / AgentRegistry / ObjectProvider` 都是没有消费者的抽象，全部裁掉——一个 `ChatClient` bean + 一个固定路径的 Controller 就是全部装配。姊妹项目 `../bill-agent/` 保留完整多 Agent 骨架，是"加第二个 Agent"该照抄的样本。

---

## 一、两个工具的分工，不是冗余

| 工具 | 数据来源 | 给什么 | 适合的问题 |
|---|---|---|---|
| `describeType` | `javap -public` | **签名**：类声明、全部 public 成员、参数与返回类型、异常 | 「String 有哪些方法」「这个 API 存在吗」 |
| `readApiDoc` | `$JAVA_HOME/lib/src.zip` | **语义**：官方 Javadoc 原文与声明代码 | 「这个方法什么时候抛异常」「参数能传 null 吗」 |

合成一个工具会让每次调用都拖回大量无关内容：问签名的人不需要 3000 行源码。

`readApiDoc` 对内部类的处理与 javap 不同：src.zip 里**没有** `java/util/Map$Entry.java` 这样的条目——内部类定义在外层类的源文件内部，所以要回退成"读 `Map.java`，再定位 `Entry` 的声明"。

---

## 二、快速开始

```powershell
# 模型服务
llama-server -hf unsloth/Qwen3-8B-GGUF:Q4_K_M --jinja -c 16384 --port 8081

# 启动本项目（端口 8082）
mvn spring-boot:run

# 云端兼容端点（key 走环境变量或项目根 .env，base-url 必须到 /v1 为止）
$env:AI_COMPAT_API_KEY = "sk-xxxxxxxx"
mvn spring-boot:run "-Dspring-boot.run.profiles=compat"
```

配置结构与 bill-agent 完全一致（`llamacpp` 骨架 + `local` 本机覆盖层 + `.env` 占位符供值），只多了端口 8082 的分配，此处不重复展开。

### 调用端点

```powershell
curl.exe "http://localhost:8082/actuator/health"

# 工具调用 + 多轮记忆
curl.exe -G "http://localhost:8082/agent/jdev/chat" --data-urlencode "message=String.join 的签名是什么" --data-urlencode "conversationId=u1"

# 流式输出（-N 关闭缓冲）；与 /chat 共用同一份记忆
curl.exe -G -N "http://localhost:8082/agent/jdev/stream" --data-urlencode "message=介绍一下 sealed class" --data-urlencode "conversationId=u1"
```

路径是**固定字面量** `/agent/jdev`，不是路径变量——只有一个 Agent 时不存在"选哪个"的问题。刻意保留 `/agent/jdev` 前缀而不缩成 `/chat`，是为了与 bill-agent 的路由同构：前端对两个后端用同一套 URL 拼装规则。

前端在 `../web/`，侧栏选择器切到「Java 开发助手」即连本项目。

---

## 三、项目结构

```
pom.xml                       Boot 4.1.1 parent + Spring AI BOM 2.0.1
src/main/java/com/agentdev/jdev/
  JdevAgentApplication.java   启动类
  JdevConfiguration.java      ★ 唯一 ChatClient bean：system prompt + tools + memory advisor
  JdkApiTools.java            2 个只读 @Tool —— javap 查签名、src.zip 读 Javadoc 原文
  JdevController.java         /agent/jdev/chat 与 /stream（固定字面量路径）
src/main/resources/
  application.yml             公共配置；active=llamacpp,local；端口 8082
  application-llamacpp.yml    骨架 profile：本地 llama.cpp（8081）
  application-compat.yml      DashScope / DeepSeek
  application-openai.yml      OpenAI 官方
  application-local.yml       本机覆盖层（.gitignore 忽略，缺失时静默跳过）
.env                          项目根的属性文件（.gitignore 忽略）
```

**装配只有一处**（`JdevConfiguration#jdevChatClient`）：`defaultSystem` 注入提示词（含运行中 JDK 版本）、`defaultTools` 注册两个只读工具、`defaultAdvisors` 挂记忆 advisor（默认位置＝工具循环外）。三条与 bill-agent 的装配循环逐条对应，只是从"按 spec 循环"摊平成直线代码。

**为什么可以直接把 `ChatClient.Builder` 写进单例 `@Bean` 方法参数**：builder 是 prototype 作用域，单例方法参数只解析一次——这在要 build 多个 ChatClient 时是事故（所有 Agent 共用同一个 builder、提示词互相覆盖，且能正常启动不报错），在只 build 一个时恰好正确。这条边界就是两种形态的分界线。完整论证见 `JdevConfiguration` 与 `../bill-agent/` 的 `AgentConfiguration` 类级 Javadoc。

**记忆键就是 conversationId 本身**（无 `jdev:` 前缀）：本项目只有一个 Agent 消费 `ChatMemory`。bill-agent 必须拼前缀，因为两个 Agent 共用一个 ChatMemory 实例、不加前缀会互相串词。哪天本项目长出第二个 Agent，就是迁移到 bill-agent 形态的日子。

---

## 四、工具安全：执行外部进程的三层收窄

`describeType` 启动 `javap` 进程，而**参数由模型给出，模型又可能被用户输入诱导**——参数必须当作不可信输入。三层收窄：

1. **可执行文件路径固定**，取 `java.home`（或配置项 `agent.jdev.jdk-home`），绝不接受外部传入的路径；
2. `ProcessBuilder` 用**参数数组形式**，不经 shell，因此 `& | ; >` 即使传进来也不具备特殊含义；
3. 在此之上仍加**白名单正则**：只允许字母、数字、下划线、`$` 与点。

第 3 层里有一条得单独说：**首字符不能是 `-`**。它防的不是 shell 注入，而是**参数注入**——`-version`、`--help` 这类值会被 `javap` 当成选项解析，光靠「不走 shell」防不住。同理，`javap` 的错误消息是**本地化的**，中文 Windows 上输出 GBK 编码的「错误: 找不到类」，所以代码里加了 `-J-Duser.language=en` 把它固定成 ASCII。

还有一条同样重要：**工具全程返回 `String`，不抛异常**。工具返回值会回喂给模型，一段写清楚「哪里不对、该怎么改」的文本，模型能自己纠正参数重试；抛异常则中断整轮对话，用户只看到一个 500，模型什么也学不到。`readApiDoc` 查不到成员时会列出三种可能原因并指向另一个工具，就是为了让模型有下一步可走。

`java.lang.String; dir`、`-version`、`java.lang.String | whoami` 三种输入全部在进进程之前被白名单正则拒绝。

---

## 五、运行验证

| 验证项 | 结果 |
|---|---|
| `mvn compile` | **BUILD SUCCESS**（4 个源文件） |
| `mvn spring-boot:run` | Tomcat **8082**，`/actuator/health` 返回 `UP` |
| 工具单元级验证 | 16 个 `jshell` 探针全通过（用 `jshell` 直接 `new` 出来调用，不依赖 Spring 容器与模型——把「工具本身是否正确」与「模型会不会调它」分开验）：`describeType` 的过滤保留类声明行、内部类 `Map$Entry` 签名、跨模块 `java.sql.Connection`；`readApiDoc` 的成员级 / 类级 / 嵌套类型 `ThreadLocal$ThreadLocalMap` 定位 |
| 注入拦截 | 三种恶意输入均在启动 `javap` 进程前被白名单正则拒绝 |
| 错误文案 | 查不存在的类 / 成员时返回引导文本（指向另一个工具），不抛异常 |

> **尚未端到端验证的一环**：「模型是否真会主动调这两个工具、拿到真实签名后再作答、遇到不存在的 API 时如实说『本 JDK 里没有』」——需要本地模型服务在线，待 llama-server 可用时按上述判据验收。

---

## 六、下一步

- **社区话题工具**（计划中）：为 Agent 加「Java 社区热门话题」查询能力。选型结论已定：第一个源用 Stack Exchange 官方 REST API（结构化 JSON，失败模式最少），而不是 GitHub Trending（无官方 API，只能解析 HTML）。新增工具只动 `JdkApiTools` 同级的工具类与 `JdevConfiguration` 的 `defaultTools`，装配结构不变。
