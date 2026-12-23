package com.seckill.api.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.entity.User;
import com.seckill.core.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Creates the initial ADMIN account from ADMIN_USERNAME / ADMIN_PASSWORD when both are set.
 * Fails fast on partial or weak configuration; never overwrites an existing account.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminInitializer implements ApplicationRunner {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final SeckillProperties properties;

    @Override
    public void run(ApplicationArguments args) {
        String username = properties.getAdmin().getUsername() == null ? "" : properties.getAdmin().getUsername().trim();
        String password = properties.getAdmin().getPassword() == null ? "" : properties.getAdmin().getPassword();
        if (username.isEmpty() && password.isEmpty()) {
            log.warn("ADMIN_USERNAME/ADMIN_PASSWORD not configured; skipping admin bootstrap");
            return;
        }
        if (username.isEmpty() || password.isEmpty()) {
            throw new IllegalStateException("ADMIN_USERNAME and ADMIN_PASSWORD must be configured together");
        }
        if (password.length() < 8) {
            throw new IllegalStateException("ADMIN_PASSWORD must be at least 8 characters");
        }
        User existing = userMapper.selectOne(Wrappers.<User>lambdaQuery().eq(User::getUsername, username));
        if (existing != null) {
            log.info("Admin bootstrap skipped: username '{}' already exists", username);
            return;
        }
        User admin = new User();
        admin.setUsername(username);
        admin.setPassword(passwordEncoder.encode(password));
        admin.setNickname("Administrator");
        admin.setRole(SeckillConstants.ROLE_ADMIN);
        admin.setStatus(1);
        userMapper.insert(admin);
        log.info("Admin user '{}' created", username);
    }
}
