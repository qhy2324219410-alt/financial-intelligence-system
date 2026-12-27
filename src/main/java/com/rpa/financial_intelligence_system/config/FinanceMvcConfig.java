// [AI-MIG v1.0.1 | 2026-12-27] Spring MVC 的异步响应执行器。该设置作用于整个 MVC 应用。
package com.rpa.financial_intelligence_system.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.VirtualThreadTaskExecutor;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class FinanceMvcConfig implements WebMvcConfigurer {
    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        // 使用 JDK 21 虚拟线程处理异步响应写入。文档索引仍走独立的 ragTaskExecutor。
        configurer.setTaskExecutor(new VirtualThreadTaskExecutor("mvc-stream-"));
    }
}
