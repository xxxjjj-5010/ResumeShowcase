package com.agenthub.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * AgentHub 应用入口。
 *
 * <p>模块划分刻意做成三层：{@code agenthub-common}（统一返回 / 错误码）、
 * {@code agenthub-core}（框架无关的编排与检索核心）、{@code agenthub-app}（本模块，负责接入）。
 * 核心层不引任何 Spring 依赖，所以它的单测能在没有 Spring 上下文、没有中间件的情况下跑完 ——
 * 这是"改一行核心逻辑 20 秒内知道有没有回归"的前提。
 */
@SpringBootApplication
public class AgentHubApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentHubApplication.class, args);
    }
}
