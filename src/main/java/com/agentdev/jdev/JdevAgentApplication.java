package com.agentdev.jdev;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Java 开发助手 Agent —— <b>单 Agent 简化形态</b>（Spring AI 2.0 + Spring Boot 4.1）。
 *
 * <p>本项目从原先的 AgentDev 多 Agent 骨架中独立出来：只有一个 Agent 时，
 * Registry / AgentSpec / 通用分派端点都是没有消费者的抽象，全部裁掉——
 * 一个 {@code ChatClient} bean（见 {@link JdevConfiguration}）+ 一个
 * 固定路径的 {@link JdevController} 就是全部装配。
 *
 * <p>与之对照：姊妹项目 {@code bill-agent} 保留了完整的多 Agent 骨架
 * （AgentSpec / AgentConfiguration / AgentRegistry），是"加第二个 Agent"该照抄的样本。
 * 本项目长出第二个 Agent 的那天，就是整体迁移到那个形态的日子。
 *
 * <p>端口用 <b>8082</b>：8080 留给 bill-agent（两者可以同时开着，前端各连各的），
 * 8081 是 llama-server 的默认占用。模型服务照旧在 8081：
 * <pre>
 *   llama-server -hf unsloth/Qwen3-8B-GGUF:Q4_K_M --jinja -c 16384 --port 8081
 *   mvn spring-boot:run        # 本项目默认 profile 同为 llamacpp
 * </pre>
 *
 * @author zhexan
 */
@SpringBootApplication
public class JdevAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(JdevAgentApplication.class, args);
    }
}
