package com.seckill.api.dto;

public record LoginVO(String token, String tokenType, long expiresInSeconds, UserVO user) {
}
