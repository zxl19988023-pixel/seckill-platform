package com.seckill.api.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.seckill.api.dto.LoginRequest;
import com.seckill.api.dto.LoginVO;
import com.seckill.api.dto.RegisterRequest;
import com.seckill.api.dto.UserVO;
import com.seckill.api.security.JwtUtil;
import com.seckill.common.api.ErrorCode;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.entity.User;
import com.seckill.core.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class UserService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;

    public UserVO register(RegisterRequest request) {
        String username = request.username().trim();
        Long existing = userMapper.selectCount(Wrappers.<User>lambdaQuery().eq(User::getUsername, username));
        if (existing != null && existing > 0) {
            throw new SeckillException(ErrorCode.USERNAME_EXISTS);
        }
        User user = new User();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(request.password()));
        user.setNickname(request.nickname() == null || request.nickname().isBlank()
                ? username : request.nickname().trim());
        user.setRole(SeckillConstants.ROLE_USER);
        user.setStatus(1);
        try {
            userMapper.insert(user);
        } catch (DuplicateKeyException e) {
            throw new SeckillException(ErrorCode.USERNAME_EXISTS);
        }
        return toVO(user);
    }

    public LoginVO login(LoginRequest request) {
        String username = request.username().trim();
        User user = userMapper.selectOne(Wrappers.<User>lambdaQuery().eq(User::getUsername, username));
        if (user == null || !passwordEncoder.matches(request.password(), user.getPassword())) {
            throw new SeckillException(ErrorCode.BAD_CREDENTIALS);
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            throw new SeckillException(ErrorCode.USER_DISABLED);
        }
        String token = jwtUtil.generateToken(user);
        return new LoginVO(token, "Bearer", jwtUtil.getExpirationSeconds(), toVO(user));
    }

    public UserVO getUserInfo(long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new SeckillException(ErrorCode.UNAUTHORIZED);
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            throw new SeckillException(ErrorCode.USER_DISABLED);
        }
        return toVO(user);
    }

    static UserVO toVO(User user) {
        return new UserVO(user.getId(), user.getUsername(), user.getNickname(), user.getRole());
    }
}
