package com.seckill.api.security;

import com.seckill.common.api.ErrorCode;
import com.seckill.common.exception.SeckillException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

public final class SecurityUtils {

    private SecurityUtils() {
    }

    public static LoginUser currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof LoginUser user)) {
            throw new SeckillException(ErrorCode.UNAUTHORIZED);
        }
        return user;
    }
}
