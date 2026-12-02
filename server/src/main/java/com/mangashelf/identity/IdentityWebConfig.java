package com.mangashelf.identity;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/** 注册身份参数解析器（@AuthUser / @OptionalAuthUser），归属 identity 模块避免 config 反向依赖（ADR-001）。 */
@Configuration
public class IdentityWebConfig implements WebMvcConfigurer {

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CurrentUserResolver());
        resolvers.add(new OptionalAuthUserResolver());
    }
}
