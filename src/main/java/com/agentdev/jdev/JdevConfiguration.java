package com.agentdev.jdev;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Java 开发助手配置文件
 *
 * <p><b>为什么这里可以直接把 {@code ChatClient.Builder} 写进单例 {@code @Bean} 方法的参数</b>：
 * bill-agent 那边的注释专门警告过——builder 是 prototype 作用域，写进单例方法参数只在启动时
 * 解析一次，于是多个 Agent 共享同一个 builder 实例、互相覆盖提示词。
 * 但那个坑的前提是"要 build <b>多个</b> ChatClient"。本项目只 build 一个，
 * @author zhexan
 */
@Configuration
public class JdevConfiguration {

    /**
     * 系统提示词模板。
     *
     * <p><b>为什么要把 JDK 版本注入进去</b>：模型不知道"现在"是哪个版本，
     * 它的训练数据横跨 JDK 8 到 21，默认会给出混合答案（比如在 JDK 17 的环境里
     * 推荐 {@code new Integer(int)}）。把运行中的版本明确告诉它，
     * 它至少能在回答里标注"这是 JDK 17 的行为"，而不是让读者自己去猜适用范围。
     * 版本取自 {@code java.version}，也就是<b>实际运行本应用的那个 JDK</b>，
     * 与 {@link JdkApiTools} 查询的是同一个，两者不会打架。
     *
     * <p>第 6 条同样重要：不加它，模型会对"什么是不可变对象"这种概念题也去调工具，
     * 白白增加一次进程调用与几千 token。约束要给得对称——<b>该查的必须查，不该查的别查</b>。
     */
    static final String SYSTEM_PROMPT_TEMPLATE = """
            你是 Java 开发助手，专门解答 JDK 自带 API 的用法。当前运行的 JDK 版本是 %s。请严格遵守：
            1. 凡涉及 JDK 类、方法、字段的名称、参数、返回值或抛出的异常，必须先调用工具查询，
               严禁凭记忆作答。你的记忆横跨多个 JDK 版本，而用户面对的是上面这个版本。
            2. 查签名与成员清单用 describeType；查用途、参数语义、异常情况、示例与注意事项用 readApiDoc。
               不确定某个 API 是否真的存在时，先用 describeType 验证，再决定怎么回答。
            3. 工具报告「找不到类」或「没找到成员」时，如实告诉用户这个 JDK 里没有它，
               不要改写成名字相近的 API，也不要凭记忆补一个签名出来。
            4. 内部类与嵌套类的名字用 $ 连接外层类，例如 java.util.Map$Entry。
            5. 回答中给出的代码示例，其中每一个 JDK API 都必须来自工具返回的内容。
            6. 用户问概念、原理或设计取舍时可以直接回答，不必强行调工具；
               但只要答案里出现具体的方法签名，就必须先查。
            7. 引用工具结果时说明信息来源（例如「按 JDK 17 的官方源码」），
               不要把工具返回的 Javadoc 原文当成你自己的话直接堆给用户。
            """;

    /**
     * <p>不使用 {@code ChatClient.create(chatModel)}：那条路会绕过自动配置，
     * 可观测性埋点与全部 {@code ChatClientBuilderCustomizer} 失效。
     *
     * @param builder     自动配置的 prototype builder，本容器只消费这一次，直接注入恰好正确
     * @param chatMemory  自动配置的滑动窗口记忆（20 条，InMemory）
     * @param jdkApiTools 两个只读工具所在的 bean，整体注册为 defaultTools
     */
    @Bean
    ChatClient jdevChatClient(ChatClient.Builder builder, ChatMemory chatMemory, JdkApiTools jdkApiTools) {
        return builder
                .defaultSystem(SYSTEM_PROMPT_TEMPLATE.formatted(System.getProperty("java.version")))
                .defaultTools(jdkApiTools)
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                .build();
    }
}
