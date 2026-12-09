package io.github.eurekamcp.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

// 不启用 @EnableDiscoveryClient：网关自己轮询 /eureka/apps（EurekaRegistry），
// 不需要 Spring Cloud 的注册/心跳，避免无意义的注册失败日志。
@ConfigurationPropertiesScan
@EnableScheduling
@SpringBootApplication
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
