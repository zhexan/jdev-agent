package com.agentdev.jdev;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * Java 开发助手的端点 —— 路径里是<b>固定字面量</b>，不是路径变量。
 * <ul>
 *   <li>{@code conversationId} 参数与默认值 {@code default} 原样保留——记忆 advisor 对空值
 *       直接断言失败（{@code IllegalArgumentException: conversationId cannot be null}），
 *       且异常发生在 Reactor 线程上、绕开 Controller 的返回语义，前端只见一条
 *       {@code Aggregation Error}；</li>
 *   <li>{@code /chat} 与 {@code /stream} 共用同一份记忆——两个端点传同一个
 *       conversationId，"流式问一句、非流式追问"能接上上下文。</li>
 * </ul>
 *
 * @author zhexan
 */
@RestController
@RequestMapping("/agent/jdev")
public class JdevController {

    private final ChatClient jdev;

    /**
     * 按类型注入就是单 Agent 形态的正确写法：容器里只有一个 ChatClient bean，
     */
    public JdevController(ChatClient jdev) {
        this.jdev = jdev;
    }

    /**
     * 对话 + 工具调用 + 多轮记忆。
     *
     * <pre>
     * curl -G "<a href="http://localhost:8082/agent/jdev/chat">...</a>" --data-urlencode "message=String.join 的签名是什么" --data-urlencode "conversationId=u1"
     * </pre>
     *
     * <p>记忆键就是 conversationId 本身（无前缀），原因见 {@link JdevConfiguration} 类注释。
     * 观察工具调用轨迹：打开 {@code logging.level.org.springframework.ai=DEBUG}。
     */
    @GetMapping("/chat")
    public String chat(
            @RequestParam String message,
            @RequestParam(defaultValue = "default") String conversationId) {
        return jdev.prompt()
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .call()
                .content();
    }

    /**
     * 流式输出，返回 {@code Flux<String>} 逐 token 推送。
     *
     * <pre>
     * curl -N "<a href="http://localhost:8082/agent/jdev/stream?message=">...</a>介绍一下 sealed class"
     * </pre>
     *
     * <p>务必加 {@code -N} 关闭 curl 缓冲；conversationId 与 {@code /chat} 同键，
     * 两端点可交替追问。
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(
            @RequestParam String message,
            @RequestParam(defaultValue = "default") String conversationId) {
        return jdev.prompt()
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
                .stream()
                .content();
    }
}
