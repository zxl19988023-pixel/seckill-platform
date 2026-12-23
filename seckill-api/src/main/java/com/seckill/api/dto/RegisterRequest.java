package com.seckill.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record RegisterRequest(
        @NotBlank @Pattern(regexp = "^[a-zA-Z0-9_]{3,32}$", message = "用户名只能包含字母、数字、下划线，长度 3-32")
        String username,
        @NotBlank @Size(min = 8, max = 72, message = "密码长度必须在 8-72 之间")
        String password,
        @Size(max = 64, message = "昵称长度不能超过 64")
        String nickname
) {
}
