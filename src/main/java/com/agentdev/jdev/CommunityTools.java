package com.agentdev.jdev;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

@Component
public class CommunityTools {

    @Tool(description = """
            获取Java社区的热门话题
            """)
    public String fetchCommunityTopic() {
        return null;
    }
}
