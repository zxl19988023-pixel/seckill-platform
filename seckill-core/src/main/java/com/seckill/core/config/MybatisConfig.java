package com.seckill.core.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

@Configuration
@MapperScan("com.seckill.core.mapper")
public class MybatisConfig {
}
