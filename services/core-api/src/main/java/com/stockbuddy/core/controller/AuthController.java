package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.AuthResponse;
import com.stockbuddy.core.controller.dto.AuthUserView;
import com.stockbuddy.core.controller.dto.LoginRequest;
import com.stockbuddy.core.controller.dto.RegisterRequest;
import com.stockbuddy.core.security.JwtTokenProvider;
import com.stockbuddy.core.service.AuthService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

@RestController
@RequestMapping("/api/v2/auth")
public class AuthController {

    private final AuthService authService;
    private final JwtTokenProvider tokenProvider;
    private final String cookieName;

    public AuthController(AuthService authService, JwtTokenProvider tokenProvider,
                          @Value("${stockbuddy.jwt.cookie-name:stockbuddy_token}") String cookieName) {
        this.authService = authService;
        this.tokenProvider = tokenProvider;
        this.cookieName = cookieName;
    }

    @PostMapping("/register")
    public ResponseEntity<ApiResponse<AuthResponse>> register(@Valid @RequestBody RegisterRequest request) {
        AuthResponse response = authService.register(request.username(), request.password());
        return withAuthCookie(response);
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthResponse>> login(@Valid @RequestBody LoginRequest request) {
        AuthResponse response = authService.login(request.username(), request.password());
        return withAuthCookie(response);
    }

    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(HttpServletRequest request) {
        authService.logout(resolveToken(request));
        ResponseCookie cleared = ResponseCookie.from(cookieName, "")
                .httpOnly(true).sameSite("Lax").path("/").maxAge(Duration.ZERO).build();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cleared.toString())
                .body(ApiResponse.ok());
    }

    @GetMapping("/me")
    public ApiResponse<AuthUserView> me() {
        return ApiResponse.ok(authService.currentUser());
    }

    private ResponseEntity<ApiResponse<AuthResponse>> withAuthCookie(AuthResponse response) {
        ResponseCookie cookie = ResponseCookie.from(cookieName, response.token())
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(Duration.ofMinutes(tokenProvider.getExpirationMinutes()))
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(ApiResponse.ok(response));
    }

    private String resolveToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            return header.substring(7).trim();
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (cookieName.equals(cookie.getName())) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }
}
