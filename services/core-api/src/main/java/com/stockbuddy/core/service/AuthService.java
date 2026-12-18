package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.AuthResponse;
import com.stockbuddy.core.controller.dto.AuthUserView;
import com.stockbuddy.core.domain.entity.User;
import com.stockbuddy.core.domain.mapper.UserMapper;
import com.stockbuddy.core.security.JwtTokenProvider;
import com.stockbuddy.core.security.TokenBlacklist;
import com.stockbuddy.core.security.UserContext;
import io.jsonwebtoken.Claims;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private static final String INVALID_CREDENTIALS = "用户名或密码错误";

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider tokenProvider;
    private final TokenBlacklist tokenBlacklist;
    private final String dummyHash;

    public AuthService(UserMapper userMapper, PasswordEncoder passwordEncoder,
                       JwtTokenProvider tokenProvider, TokenBlacklist tokenBlacklist) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.tokenProvider = tokenProvider;
        this.tokenBlacklist = tokenBlacklist;
        // executed once so a missing username costs a BCrypt verification too (anti enumeration)
        this.dummyHash = passwordEncoder.encode("dummy-password-for-timing");
    }

    @Transactional
    public AuthResponse register(String username, String password) {
        Long existing = userMapper.selectCount(new LambdaQueryWrapper<User>().eq(User::getUsername, username));
        if (existing != null && existing > 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "用户名已存在");
        }
        User user = new User();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setRole("USER");
        user.setVipLevel(0);
        try {
            userMapper.insert(user);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "用户名已存在");
        }
        return issueToken(user);
    }

    public AuthResponse login(String username, String password) {
        User user = userMapper.selectOne(new LambdaQueryWrapper<User>()
                .eq(User::getUsername, username).last("limit 1"));
        if (user == null) {
            // still run a BCrypt comparison to avoid username enumeration by timing
            passwordEncoder.matches(password, dummyHash);
            throw new BusinessException(ErrorCode.UNAUTHORIZED, INVALID_CREDENTIALS);
        }
        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, INVALID_CREDENTIALS);
        }
        return issueToken(user);
    }

    public void logout(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        try {
            Claims claims = tokenProvider.parse(token);
            tokenBlacklist.blacklist(claims.getId(), claims.getExpiration());
        } catch (RuntimeException ignored) {
            // an already invalid/expired token is effectively logged out
        }
    }

    public AuthUserView currentUser() {
        Long userId = UserContext.requireUserId();
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return toView(user);
    }

    private AuthResponse issueToken(User user) {
        String token = tokenProvider.generateToken(user.getId(), user.getUsername(), user.getRole());
        return new AuthResponse(token, toView(user));
    }

    private AuthUserView toView(User user) {
        return new AuthUserView(user.getId(), user.getUsername(), user.getRole(), user.getVipLevel());
    }
}
