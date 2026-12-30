package com.driveflow.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 定时任务开关：默认与应用一起启用；自动测试通过 driveflow.scheduling-enabled=false 关闭后台扫描，
 * 避免调度线程与测试中的 Clock spy/Mockito 打桩并发，或误处理测试数据。
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "driveflow.scheduling-enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {}
