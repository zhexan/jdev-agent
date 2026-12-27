package com.agentdev.jdev.service;

import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

@Service
public class CommunityToolsService {

    public String fetch() {
        RestClient restClient = RestClient.builder()
                .baseUrl("https://api.stackexchange.com")
                .build();
        restClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/2.3")
                        .path("/question")
                        .queryParam("order", "desc")
                        .queryParam("sort", "hot")
                        .queryParam("tagged", "java")
                        .queryParam("site", "stackoverflow")
                        .queryParam("pagesize", 25)
                        .build())
                .retrieve()
                .body(String.class);

        return null;
    }
}
