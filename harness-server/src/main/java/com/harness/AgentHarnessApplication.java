package com.harness;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 通用 Agent Harness 后端启动入口（启用定时调度用于空闲沙盒容器自动回收）。
 */
@SpringBootApplication
@EnableScheduling
public class AgentHarnessApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentHarnessApplication.class, args);
    }
}

