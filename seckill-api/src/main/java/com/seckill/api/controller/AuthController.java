package com.seckill.api.controller;

import com.seckill.api.dto.LoginRequest;
import com.seckill.api.dto.LoginVO;
import com.seckill.api.dto.RegisterRequest;
import com.seckill.api.dto.UserVO;
import com.seckill.api.security.LoginUser;
import com.seckill.api.security.SecurityUtils;
import com.seckill.api.service.UserService;
import com.seckill.common.api.Result;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/user")
@RequiredArgsConstructor
public class AuthController {

    private final UserService userService;

    @PostMapping("/register")
    public Result<UserVO> register(@Valid @RequestBody RegisterRequest request) {
        return Result.success(userService.register(request));
    }

    @PostMapping("/login")
    public Result<LoginVO> login(@Valid @RequestBody LoginRequest request) {
        return Result.success(userService.login(request));
    }

    @GetMapping("/info")
    public Result<UserVO> info() {
        LoginUser current = SecurityUtils.currentUser();
        return Result.success(userService.getUserInfo(current.userId()));
    }
}
