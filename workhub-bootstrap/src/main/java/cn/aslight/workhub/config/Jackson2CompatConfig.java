package cn.aslight.workhub.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 给仍按 Jackson 2 写的 Bean 补一个 ObjectMapper（兼容配置）。
 *
 * <p>工程统一用 Jackson 3（{@code tools.jackson.databind.ObjectMapper}），Spring Boot 也只注册它的 ObjectMapper。
 * 需求管理测试团队协作（REQ-e28a2785）的几个测试服务在构造器里要的是 Jackson 2 的
 * {@code com.fasterxml.jackson.databind.ObjectMapper}，容器里没有这种 Bean，应用起不来
 * （2026-12-25 发布 main {@code f5c7853} 时发现：TestCaseService 等 Bean 创建失败）。
 *
 * <p>这里只补这一个 Bean，不改那些服务的代码；它们迁到 Jackson 3 之后删掉本类。
 */
@Configuration
public class Jackson2CompatConfig {

    @Bean(name = "jackson2ObjectMapper")
    public ObjectMapper jackson2ObjectMapper() {
        return new ObjectMapper();
    }
}
