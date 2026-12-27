package com.agentdev.jdev;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * jdev Agent 的"事实来源"工具：把 JDK API 的权威性从模型的记忆换成<b>正在运行的这个 JDK 自己</b>。
 *
 * <p><b>为什么需要这两个工具</b>：模型对 JDK API 的记忆是多个版本的混合物——它可能同时记得
 * JDK 8 的 {@code new Integer(int)}、JDK 9 的 {@code List.of}、JDK 17 的 sealed class，
 * 而且天生倾向于补出一个"看起来合理"的方法名。问它 {@code String} 有没有 {@code splitByRegex}，
 * 它很可能给你编一个签名出来。这两个工具的作用是让"JDK 17 里到底有什么"这个问题有唯一答案。
 *
 * <p><b>两个工具的分工，不是冗余</b>：
 * <ul>
 *   <li>{@link #describeType} 走 {@code javap}，给<b>签名</b>——类声明、全部 public 成员、
 *       参数类型、返回值。快、权威，且内部类（{@code java.util.Map$Entry}）也能直接查。</li>
 *   <li>{@link #readApiDoc} 走 {@code $JAVA_HOME/lib/src.zip}，给<b>语义</b>——官方 Javadoc
 *       原文与实现代码。"这个方法什么时候会抛异常""参数能不能传 null""为什么这样设计"
 *       这类问题，签名答不了，Javadoc 原文比模型转述准确。</li>
 * </ul>
 * 合成一个工具会让每次调用都拖回大量无关内容：问签名的人不需要 3000 行源码。
 *
 * <p><b>安全模型（本类是项目里第一个执行外部进程的工具，这一段是重点）</b>：
 * 参数由模型给出，而模型可能被用户输入诱导，所以 {@code type} 必须当作不可信输入。三层收窄：
 * <ol>
 *   <li><b>可执行文件路径固定</b>，取自 {@code java.home}（或配置项），<b>绝不接受外部传入的路径</b>；</li>
 *   <li>{@code ProcessBuilder} 用<b>参数数组形式</b>，不经过 shell，因此 {@code & | ; >} 这些
 *       字符即使传进来也不具备特殊含义；</li>
 *   <li>在此之上仍加 {@link #FQCN} <b>白名单正则</b>：只允许字母、数字、下划线、{@code $} 与点，
 *       且首字符不能是 {@code -}（否则会被 javap 当成选项）。</li>
 * </ol>
 * 第 2 层已经足够安全，第 3 层的意义是<b>让非法输入在进进程之前就被拒</b>，
 * 并且给模型一句能据以纠正的反馈，而不是让 javap 报一个谁也看不懂的错。
 *
 * <p><b>为什么全程返回 {@code String} 而不抛异常</b>：工具的返回值会<b>回喂给模型</b>，
 * 所以一段说清楚"哪里不对、该怎么改"的错误文本，模型能自己纠正参数重试；
 * 抛异常则会中断整轮对话，用户只看到一个 500，模型什么也学不到。
 * 这是工具型 Agent 与普通 Java 方法在错误处理上的根本区别。
 *
 * @author zhexan
 */
@Component
public class JdkApiTools {

    /**
     * 全限定类名白名单。允许 {@code $} 是因为内部类在 class 文件层面就是
     * {@code java.util.Map$Entry} 这种形态，javap 也认它。
     *
     * <p>首字符限定为字母、下划线或 {@code $}，<b>排除了 {@code -}</b>：
     * 以 {@code -} 开头的参数会被 javap 解析成选项，那是另一类注入（参数注入），
     * 与 shell 注入不同，光靠"不走 shell"防不住。
     */
    private static final Pattern FQCN = Pattern.compile("^[A-Za-z_$][\\w$]*(\\.[A-Za-z_$][\\w$]*)*$");

    /** 单次工具返回的字符上限。{@code java.lang.String} 的源码约 3800 行，不截断会直接吃掉整个上下文窗口。 */
    private static final int MAX_OUTPUT_CHARS = 8000;

    /** javap 进程超时。正常不到 1 秒，给到 15 秒是为了覆盖冷启动与杀软扫描；超时后强制销毁，不留僵尸进程。 */
    private static final int TIMEOUT_SECONDS = 15;

    /** 定位到成员声明后向下最多取多少行。JDK 里绝大多数方法体都在这个范围内。 */
    private static final int MAX_MEMBER_LINES = 60;

    /** 类级文档向下取的行数，只要类声明与紧邻的字段/常量，不要整个类体。 */
    private static final int CLASS_DOC_TAIL_LINES = 15;

    /** 过滤词长度上限。它只做字符串包含匹配、不进进程也不拼路径，限长纯粹是为了避免无意义的超长输入。 */
    private static final int MAX_FILTER_CHARS = 80;

    private final Path javap;
    private final Path srcZip;

    /**
     * src.zip 的条目索引：{@code java/lang/String.java} → {@code java.base/java/lang/String.java}。
     *
     * <p><b>为什么必须建索引而不能拼路径</b>：JDK 9 之后 src.zip 里的条目带模块名前缀，
     * 而模块名<b>因发行版而异</b>——本机 Zulu 17 有 73 个不同前缀，其中还包含
     * {@code com.azul.crs.client} 这种发行版私有的。硬编码 {@code java.base/} 只对
     * 核心类成立，问到 {@code java.sql.Connection} 就废了。
     *
     * <p><b>为什么懒加载</b>：14947 个条目，遍历一次几十毫秒、占内存约 1–2 MB。
     * 放在构造器里做会拖慢启动，而多数请求（闲聊、问概念）根本用不到源码查询。
     */
    private final Map<String, String> sourceIndex = new ConcurrentHashMap<>();

    private volatile boolean indexReady;

    /**
     * @param configuredHome 可选的 JDK 根目录，留空则取 {@code java.home}。
     *                       留这个口子的原因是：某些精简发行版或 JRE 不带 {@code lib/src.zip}，
     *                       此时可以指向另一个完整 JDK，而不必换运行应用的 JVM。
     */
    public JdkApiTools(@Value("${agent.jdev.jdk-home:}") String configuredHome) {
        Path home = (configuredHome == null || configuredHome.isBlank())
                ? Path.of(System.getProperty("java.home"))
                : Path.of(configuredHome.trim());
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        this.javap = home.resolve("bin").resolve(windows ? "javap.exe" : "javap");
        this.srcZip = home.resolve("lib").resolve("src.zip");
    }

    // ========== 工具一：签名 ==========

    /**
     * 用 {@code javap -public} 取一个类的权威签名。
     *
     * <p>{@code -J-Duser.language=en} 不是可有可无的装饰：<b>javap 的错误消息是本地化的</b>，
     * 中文 Windows 上它输出"错误: 找不到类: xxx"，而 JVM 的默认字符集在 Java 17 上仍是平台编码
     * （这里是 GBK），按 UTF-8 读就是乱码。强制英文 locale 后消息变成纯 ASCII，
     * 任何字符集都能正确读出——比去猜对方用了什么编码可靠得多。
     *
     * @param type         全限定类名
     * @param memberFilter 可选的成员名过滤词
     * @return 签名文本，或一段说明失败原因、可供模型据以纠正的文本
     */
    @Tool(description = "查询 JDK 类的权威 public 签名：类声明、全部 public 方法与字段、参数类型、返回值、抛出的异常。"
            + "当需要确认某个 JDK 类有哪些方法、方法的准确名称与参数个数、某个 API 是否真实存在时使用。"
            + "这是签名的唯一可靠来源，回答 JDK API 前应先调用本工具，不要凭记忆。")
    public String describeType(
            @ToolParam(description = "全限定类名，例如 java.lang.String、java.util.concurrent.ConcurrentHashMap；"
                    + "内部类或嵌套类用 $ 连接外层类，例如 java.util.Map$Entry") String type,
            @ToolParam(required = false, description = "可选。方法名或字段名的一部分，只保留签名中相关的行以节省篇幅，"
                    + "例如 join。留空则返回全部 public 成员。") String memberFilter) {

        String typeError = checkType(type);
        if (typeError != null) {
            return typeError;
        }
        String target = type.trim();
        if (!Files.isRegularFile(javap)) {
            return "javap 不可用：未找到 " + javap + "。当前 JVM 可能是不含开发工具的精简发行版，"
                    + "可通过配置项 agent.jdev.jdk-home 指定一个完整 JDK 的根目录。";
        }

        List<String> command = List.of(
                javap.toString(),
                "-J-Duser.language=en",
                "-J-Duser.country=US",
                "-J-Dfile.encoding=UTF-8",
                "-public",
                target);

        String stdout;
        String stderr;
        int exitCode;
        try {
            Process process = new ProcessBuilder(command).start();
            // 两个流都要读，且必须在 waitFor 之前读完：只读一个而另一个填满管道缓冲区时，
            // 子进程会阻塞在写操作上，父进程阻塞在 waitFor 上，互相等成死锁。
            stdout = readFully(process, true);
            stderr = readFully(process, false);
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "javap 执行超过 " + TIMEOUT_SECONDS + " 秒未返回，已终止。查询的类是 " + target + "。";
            }
            exitCode = process.exitValue();
        } catch (IOException e) {
            return "启动 javap 失败：" + e.getMessage() + "。路径为 " + javap + "。";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "javap 执行被中断，请重试。";
        }

        if (exitCode != 0) {
            // javap 对不存在的类返回退出码 1，消息形如 "Error: class not found: xxx"。
            // 这句话要原样回喂给模型——它据此就能知道该说"JDK 17 里没有这个类"，而不是编一个出来。
            String reason = stderr.isBlank() ? stdout : stderr;
            return "查询失败（javap 退出码 " + exitCode + "）：" + reason.trim()
                    + "\n若类名确认无误，说明它不是本 JDK（" + runtimeVersion() + "）自带的类，"
                    + "不要凭记忆描述它的 API。";
        }

        String signature = applyFilter(stdout, memberFilter);
        return truncate(signature);
    }

    // ========== 工具二：源码与 Javadoc ==========

    /**
     * 从 {@code src.zip} 读一个类或它的某个成员的 Javadoc 原文与声明。
     *
     * <p><b>内部类的处理与 javap 不同，这是实测出来的</b>：src.zip 里<b>没有</b>
     * {@code java/util/Map$Entry.java} 这样的条目——内部类定义在外层类的源文件内部。
     * 所以遇到 {@code java.util.Map$Entry} 要回退成"读 {@code Map.java}，再在其中定位
     * {@code Entry} 的声明"，而不是直接拿 {@code $} 后的名字去查条目。
     *
     * @param type   全限定类名，可含 {@code $}
     * @param member 可选的成员名；查内部类时可留空，会自动用内部类的简单名去定位
     * @return Javadoc 与声明文本，或说明失败原因的文本
     */
    @Tool(description = "读取 JDK 类或其某个成员的官方 Javadoc 注释原文与声明代码。"
            + "当需要了解某个方法的用途、参数含义、返回值语义、什么情况下抛异常、使用示例或注意事项时使用；"
            + "也用于查询类级别的整体说明。返回的是 JDK 官方文档原文，比转述准确，"
            + "回答「这个 API 怎么用」之前应先调用本工具。")
    public String readApiDoc(
            @ToolParam(description = "全限定类名，例如 java.util.stream.Stream；"
                    + "内部类用 $ 连接，例如 java.util.Map$Entry") String type,
            @ToolParam(required = false, description = "可选。要精确定位的方法名或字段名，例如 join。"
                    + "给出时返回该成员完整的 Javadoc 与声明；留空则返回类级别的文档与声明。"
                    + "查内部类时也可留空，会自动定位内部类自身的声明。") String member) {

        String typeError = checkType(type);
        if (typeError != null) {
            return typeError;
        }
        if (!Files.isRegularFile(srcZip)) {
            return "JDK 源码包不可用：未找到 " + srcZip + "。当前 JVM 可能是不带源码的精简发行版，"
                    + "可通过配置项 agent.jdev.jdk-home 指定一个完整 JDK 的根目录。"
                    + "此时请改用 describeType 获取签名。";
        }

        String target = type.trim();
        int dollar = target.indexOf('$');
        String outer = dollar > 0 ? target.substring(0, dollar) : target;
        // 查内部类且没给成员名时，用内部类的简单名当定位目标：
        // readApiDoc("java.util.Map$Entry", null) 应当返回 Entry 接口自己的声明与文档。
        boolean explicitMember = member != null && !member.isBlank();
        String wanted = explicitMember
                ? member.trim()
                : (dollar > 0 ? target.substring(target.lastIndexOf('$') + 1) : null);
        // 找嵌套类型的声明与找一个普通成员，判据必须不同：详见 findDeclaration
        boolean wantType = !explicitMember && dollar > 0;

        String entryName = sourceIndex().get(outer.replace('.', '/') + ".java");
        if (entryName == null) {
            return "src.zip 里没有 " + outer + " 的源文件（已按 " + runtimeVersion()
                    + " 的源码包检索）。它可能不是 JDK 自带的类，或属于未随本发行版提供源码的模块。"
                    + "不要凭记忆描述它的 API。";
        }

        List<String> lines;
        try {
            lines = readEntry(entryName);
        } catch (IOException e) {
            return "读取源码条目 " + entryName + " 失败：" + e.getMessage();
        }
        if (lines == null) {
            return "源码条目 " + entryName + " 在索引之后消失了，请重试。";
        }

        String rendered = (wanted == null)
                ? renderClassDoc(lines, outer.substring(outer.lastIndexOf('.') + 1), entryName)
                : renderMemberDoc(lines, wanted, entryName, wantType);
        return truncate(rendered);
    }

    // ========== 校验与进程 ==========

    /** 校验类名，合法返回 {@code null}，不合法返回一段可直接回喂给模型的说明。 */
    private static String checkType(String type) {
        if (type == null || type.isBlank()) {
            return "参数 type 不能为空。请给出全限定类名，例如 java.lang.String。";
        }
        String trimmed = type.trim();
        if (trimmed.length() > 300 || !FQCN.matcher(trimmed).matches()) {
            return "参数 type 不是合法的全限定类名：" + type
                    + "。只允许字母、数字、下划线、$ 与点，且不能以 - 开头，"
                    + "例如 java.lang.String 或 java.util.Map$Entry。";
        }
        return null;
    }

    /**
     * 读完子进程的一个流。
     *
     * <p>用 {@code ProcessBuilder} 的参数数组形式时，每个参数独立传给操作系统，
     * 不经 shell 解析，因此这里读到的输出不会因为参数里的特殊字符而错乱。
     */
    private static String readFully(Process process, boolean stdout) throws IOException {
        // javap 的正常输出是类签名（纯 ASCII），强制英文 locale 后错误消息也是 ASCII，
        // 所以这里固定按 UTF-8 读，不去猜平台编码。
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                stdout ? process.getInputStream() : process.getErrorStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        }
    }

    /**
     * 按过滤词裁剪签名输出。
     *
     * <p>保留三类行：类声明行（第一行有效内容，给出继承与泛型信息）、命中过滤词的行、
     * 以及结尾的 {@code }}。中间几百个无关成员被丢掉——{@code java.lang.String} 的
     * public 成员有 130 行，问 {@code join} 时没必要把它们全塞进上下文。
     */
    private static String applyFilter(String signature, String memberFilter) {
        if (memberFilter == null || memberFilter.isBlank()) {
            return signature;
        }
        String keyword = memberFilter.trim();
        if (keyword.length() > MAX_FILTER_CHARS) {
            keyword = keyword.substring(0, MAX_FILTER_CHARS);
        }
        List<String> lines = signature.lines().toList();
        List<String> kept = new ArrayList<>();
        int headerTaken = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            // 前两行有效内容无条件保留：javap 的第一行是 Compiled from X.java，第二行是类声明。
            // 类声明带着继承关系、实现的接口与泛型形参，是模型判断"这个类型到底是什么"的依据，
            // 不能因为它没命中过滤词就丢掉——早先只留一行，结果过滤后的输出里只剩
            // Compiled from 与几个方法，模型无从得知 String 实现了 CharSequence。
            if (headerTaken < 2) {
                kept.add(line);
                headerTaken++;
                continue;
            }
            if (trimmed.equals("}") || line.contains(keyword)) {
                kept.add(line);
            }
        }
        if (kept.size() <= 3) {
            // 3 = 两行头部 + 结尾的 }，等于没有任何成员命中过滤词
            return "在 " + keyword + " 上没有匹配到任何 public 成员。完整签名如下：\n" + signature;
        }
        return "（已按 \"" + keyword + "\" 过滤，只列出相关成员；需要完整清单请把 memberFilter 留空）\n"
                + String.join("\n", kept);
    }

    // ========== src.zip 索引与渲染 ==========

    /** 懒加载并缓存条目索引。双重检查是为了让并发首次调用只遍历一次 zip。 */
    private Map<String, String> sourceIndex() {
        if (!indexReady) {
            synchronized (this) {
                if (!indexReady) {
                    try (ZipFile zip = new ZipFile(srcZip.toFile())) {
                        Enumeration<? extends ZipEntry> entries = zip.entries();
                        while (entries.hasMoreElements()) {
                            String name = entries.nextElement().getName();
                            int slash = name.indexOf('/');
                            // 剥掉模块前缀，只留 java/lang/String.java 这段作为查询键。
                            // JPMS 不允许 split package，同一个包只属于一个模块，因此键不会冲突；
                            // 仍用 putIfAbsent 兜底，冲突时保留先遇到的那个。
                            if (slash > 0 && name.endsWith(".java")) {
                                sourceIndex.putIfAbsent(name.substring(slash + 1), name);
                            }
                        }
                    } catch (IOException e) {
                        // 索引失败不该让工具抛异常：留空索引，后续查询会走"没找到源文件"分支，
                        // 那段文本已经说明了原因，模型能据此改用 describeType。
                        sourceIndex.clear();
                    }
                    indexReady = true;
                }
            }
        }
        return sourceIndex;
    }

    /** 从 zip 里按精确条目名读一个源文件的全部行。每次重新打开 zip，避免长期持有文件句柄。 */
    private List<String> readEntry(String entryName) throws IOException {
        try (ZipFile zip = new ZipFile(srcZip.toFile())) {
            ZipEntry entry = zip.getEntry(entryName);
            if (entry == null) {
                return null;
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
                return reader.lines().toList();
            }
        }
    }

    /** 类级文档：类声明行 + 它上方紧邻的 Javadoc + 下方少量行（字段与常量），跳过 license 头与 import。 */
    private static String renderClassDoc(List<String> lines, String simpleName, String entryName) {
        int decl = -1;
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (isCommentLine(trimmed) || trimmed.startsWith("import ") || trimmed.startsWith("package ")) {
                continue;
            }
            // 顶层声明必然带修饰符且含类型关键字，这个特征足以把它与方法体里的普通行区分开
            if (trimmed.contains(" " + simpleName)
                    && (trimmed.contains(" class ") || trimmed.contains(" interface ")
                    || trimmed.contains(" enum ") || trimmed.contains(" record ")
                    || trimmed.contains(" @interface "))) {
                decl = i;
                break;
            }
        }
        if (decl < 0) {
            return "在 " + entryName + " 里没能定位到类型 " + simpleName + " 的声明。"
                    + "可改用 describeType 获取它的签名。";
        }
        int start = collectDocStart(lines, decl);
        int end = Math.min(lines.size() - 1, decl + CLASS_DOC_TAIL_LINES);
        return "来源：" + entryName + "（" + runtimeVersion() + " 官方源码，第 "
                + (start + 1) + "–" + (end + 1) + " 行）\n\n"
                + String.join("\n", lines.subList(start, end + 1));
    }

    /**
     * 成员级文档：从声明行向上收集紧邻的 Javadoc 与注解，向下取到花括号平衡或行数上限。
     *
     * <p><b>这是启发式，不是 Java 解析器</b>，而且刻意如此：写一个能正确处理字符串字面量、
     * 字符字面量、注释内花括号的解析器，代码量会超过本类其余部分之和，而收益只是
     * "截取的行范围更精确几行"。给模型看的素材，宁可多给几行，不值得为此引入一个解析器。
     * 花括号计数在 JDK 源码上的实际表现足够好，失败模式是多取或少取几行，不是取错成员。
     */
    private static String renderMemberDoc(List<String> lines, String name, String entryName, boolean wantType) {
        int decl = findDeclaration(lines, name, wantType);
        if (decl < 0) {
            return "在 " + entryName + " 里没找到名为 " + name + " 的成员声明。可能原因："
                    + "① 它是从父类或父接口继承来的（源文件里只有本类自己声明的成员，"
                    + "继承来的请用 describeType 查对应父类型）；"
                    + "② 实际名字与 " + name + " 拼写不同（用 describeType 看完整成员清单）；"
                    + "③ 它不是 public 成员。";
        }
        int start = collectDocStart(lines, decl);
        int end = findMemberEnd(lines, decl);
        return "来源：" + entryName + "（" + runtimeVersion() + " 官方源码，第 "
                + (start + 1) + "–" + (end + 1) + " 行，成员 " + name + "）\n\n"
                + String.join("\n", lines.subList(start, end + 1));
    }

    /**
     * 找成员声明行：优先取<b>最早</b>的"带声明标记"的行，一行都没有才退回最早的宽松匹配。
     *
     * <p><b>必须是两轮完整扫描，不能边扫边返回</b>。早先的实现是"扫到第一个带修饰符的就返回"，
     * 于是查 {@code java.util.Map$Entry} 时命中了 Entry 接口<b>内部</b>的静态方法
     * {@code comparingByKey()}：它出现得比 {@code interface Entry<K, V>} 声明更晚，
     * 但带 {@code public static} 修饰符，于是把真正的声明顶掉了。
     * 现在宽松命中只记录不返回，严格命中才有机会在更早的位置胜出。
     *
     * <p>两种判据单独都不充分，所以要合起来用：只认修饰符会漏掉嵌套类型声明
     * （JDK 源码里 {@code interface Entry<K, V>} 不带 public）与接口中的抽象方法；
     * 完全不认修饰符，则会命中别的方法体内部对同名方法的调用。
     *
     * <p><b>{@code wantType} 为真时换一套更严的判据</b>：查嵌套类型（如
     * {@code java.lang.ThreadLocal$ThreadLocalMap}）时，光看修饰符仍然不够——
     * {@code ThreadLocal} 里有一句 {@code static ThreadLocalMap createInheritedMap(...)}
     * 出现在类声明<b>之前</b>，它带 {@code static} 修饰符、且含有完整单词
     * {@code ThreadLocalMap}，于是又被它顶掉。所以这时只认"类型关键字之后紧跟这个名字"
     * 的行，即 {@link #isTypeDeclaration}。{@code wantType} 为真表示要找的是嵌套类型的声明，
     * 为假表示要找的是普通方法或字段。
     */
    private static int findDeclaration(List<String> lines, String name, boolean wantType) {
        int loose = -1;
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (isCommentLine(trimmed) || trimmed.startsWith("@") || trimmed.startsWith("import ")) {
                continue;
            }
            int at = indexOfWord(trimmed, name);
            if (at < 0) {
                continue;
            }
            int after = at + name.length();
            if (after >= trimmed.length()) {
                continue;
            }
            char next = trimmed.charAt(after);
            // 名字后面紧跟这些字符才像声明：( 方法、; 抽象方法或字段、= 字段初始化、
            // < 泛型方法、空格 后接返回类型或参数
            if (next != '(' && next != ';' && next != '=' && next != '<' && next != ' ') {
                continue;
            }
            if (loose < 0) {
                loose = i;                 // 只记录最早的宽松命中，不立即返回
            }
            boolean hit = wantType ? isTypeDeclaration(trimmed, name) : hasDeclarationMarker(trimmed);
            if (hit) {
                return i;
            }
        }
        return loose;
    }

    /**
     * 该行是否带"这是一处声明"的标记：修饰符开头，或含类型关键字。
     *
     * <p>类型关键字要同时看开头与中间：嵌套类型在 JDK 源码里既可能写成
     * {@code public interface Entry}，也可能写成包级可见的 {@code interface Entry}。
     */
    private static boolean hasDeclarationMarker(String trimmed) {
        return trimmed.startsWith("public ") || trimmed.startsWith("protected ")
                || trimmed.startsWith("private ") || trimmed.startsWith("static ")
                || trimmed.startsWith("final ") || trimmed.startsWith("abstract ")
                || trimmed.startsWith("default ") || trimmed.startsWith("synchronized ")
                || trimmed.startsWith("native ")
                || trimmed.startsWith("class ") || trimmed.startsWith("interface ")
                || trimmed.startsWith("enum ") || trimmed.startsWith("record ")
                || trimmed.contains(" class ") || trimmed.contains(" interface ")
                || trimmed.contains(" enum ") || trimmed.contains(" record ");
    }

    /**
     * 该行是否为 {@code name} 这个<b>类型</b>的声明行：类型关键字之后紧跟的必须是这个名字。
     *
     * <p>关键字后面还要验名字边界：{@code class ThreadLocalMapHolder} 不能被当成
     * {@code ThreadLocalMap} 的声明。{@code @interface} 也归到 interface 一支里处理。
     */
    private static boolean isTypeDeclaration(String trimmed, String name) {
        for (String keyword : new String[]{"class ", "interface ", "enum ", "record "}) {
            int at = trimmed.indexOf(keyword);
            if (at < 0) {
                continue;
            }
            String rest = trimmed.substring(at + keyword.length()).trim();
            if (rest.startsWith(name)
                    && (rest.length() == name.length() || !isIdentifierChar(rest.charAt(name.length())))) {
                return true;
            }
        }
        return false;
    }

    /** 从声明行向上收集紧邻的注解与 Javadoc 块，返回这段文档的起始行。 */
    private static int collectDocStart(List<String> lines, int decl) {
        int start = decl;
        int i = decl - 1;
        while (i >= 0) {
            String trimmed = lines.get(i).trim();
            if (trimmed.startsWith("@")) {                 // 注解（@Deprecated、@since 之类）
                start = i;
                i--;
            } else if (trimmed.endsWith("*/")) {           // 注释块结尾，往上找到它的开头
                int j = i;
                while (j >= 0 && !lines.get(j).trim().startsWith("/*")) {
                    j--;
                }
                if (j < 0) {
                    break;
                }
                start = j;
                i = j - 1;
            } else if (trimmed.isEmpty()) {
                i--;
            } else {
                break;                                     // 撞到上一个成员的代码，停止
            }
        }
        return start;
    }

    /** 从声明行向下取到花括号平衡处、分号处（抽象方法/字段）或行数上限，取先到者。 */
    private static int findMemberEnd(List<String> lines, int decl) {
        int depth = 0;
        boolean opened = false;
        int limit = Math.min(lines.size() - 1, decl + MAX_MEMBER_LINES);
        for (int i = decl; i <= limit; i++) {
            String line = lines.get(i);
            for (int c = 0; c < line.length(); c++) {
                char ch = line.charAt(c);
                if (ch == '{') {
                    depth++;
                    opened = true;
                } else if (ch == '}') {
                    depth--;
                }
            }
            if (opened && depth <= 0) {
                return i;
            }
            if (!opened && line.trim().endsWith(";")) {
                return i;
            }
        }
        return limit;
    }

    /** 是否为注释行。跳注释很重要：Javadoc 里频繁出现方法名（{@code @see #join}），不跳会定位到注释里去。 */
    private static boolean isCommentLine(String trimmed) {
        return trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*");
    }

    /**
     * 找 name 作为完整单词出现的位置。
     *
     * <p>两侧都不能是标识符字符，否则会拿 {@code join} 去命中 {@code joinPoint}。
     * <b>左边的 {@code .} 同样要排除</b>：{@code Comparator<Map.Entry<K,V>>} 里的
     * {@code Entry} 是一处类型<b>引用</b>，不是声明；不排除它，查嵌套类型时
     * 就会定位到某个把它当返回类型的方法上去。
     */
    private static int indexOfWord(String text, String name) {
        int from = 0;
        while (from <= text.length() - name.length()) {
            int at = text.indexOf(name, from);
            if (at < 0) {
                return -1;
            }
            char left = at == 0 ? ' ' : text.charAt(at - 1);
            boolean leftOk = at == 0 || (!isIdentifierChar(left) && left != '.');
            boolean rightOk = at + name.length() >= text.length()
                    || !isIdentifierChar(text.charAt(at + name.length()));
            if (leftOk && rightOk) {
                return at;
            }
            from = at + 1;
        }
        return -1;
    }

    private static boolean isIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static String truncate(String text) {
        if (text.length() <= MAX_OUTPUT_CHARS) {
            return text;
        }
        return text.substring(0, MAX_OUTPUT_CHARS)
                + "\n\n…（已截断，原文共 " + text.length() + " 字符。"
                + "缩小范围的办法：describeType 传 memberFilter，readApiDoc 传具体的 member。）";
    }

    /** 运行中的 JDK 版本。写进返回文本是为了让模型知道"这是哪个版本的事实"，避免它把结论跨版本外推。 */
    private static String runtimeVersion() {
        return "JDK " + System.getProperty("java.version");
    }
}
