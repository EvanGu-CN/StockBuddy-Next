package com.stockbuddy.core.security;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;

/**
 * Per-request identity holder. Always cleared in the auth filter's finally block.
 */
public final class UserContext {

    public record CurrentUser(Long userId, String username, String role) {
    }

    private static final ThreadLocal<CurrentUser> HOLDER = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(Long userId, String username, String role) {
        HOLDER.set(new CurrentUser(userId, username, role));
    }

    public static CurrentUser get() {
        return HOLDER.get();
    }

    public static Long getUserId() {
        CurrentUser current = HOLDER.get();
        return current == null ? null : current.userId();
    }

    public static Long requireUserId() {
        Long userId = getUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return userId;
    }

    public static void clear() {
        HOLDER.remove();
    }
}
