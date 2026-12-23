package com.seckill.api.security;

/**
 * Authenticated principal reconstructed from JWT claims (no per-request DB lookup).
 */
public record LoginUser(long userId, String username, String role) {

    public boolean isAdmin() {
        return "ADMIN".equals(role);
    }
}
