package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.AiProfileActivateRequest;
import com.stockbuddy.core.controller.dto.AiProfileRequest;
import com.stockbuddy.core.controller.dto.AiProfileUpdateRequest;
import com.stockbuddy.core.controller.dto.AiProfileView;
import com.stockbuddy.core.controller.dto.ConnectivityTestView;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.AiProfileService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v2/settings/ai-profiles")
public class AiProfileController {

    private final AiProfileService aiProfileService;

    public AiProfileController(AiProfileService aiProfileService) {
        this.aiProfileService = aiProfileService;
    }

    @GetMapping
    public ApiResponse<List<AiProfileView>> list() {
        return ApiResponse.ok(aiProfileService.list(UserContext.requireUserId()));
    }

    @PostMapping
    public ApiResponse<AiProfileView> save(@Valid @RequestBody AiProfileRequest request) {
        return ApiResponse.ok(aiProfileService.save(UserContext.requireUserId(), request));
    }

    @PutMapping("/{id:\\d+}")
    public ApiResponse<AiProfileView> update(@PathVariable Long id,
                                             @Valid @RequestBody AiProfileUpdateRequest request) {
        return ApiResponse.ok(aiProfileService.update(UserContext.requireUserId(), id, request));
    }

    @DeleteMapping("/{id:\\d+}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        aiProfileService.delete(UserContext.requireUserId(), id);
        return ApiResponse.ok(null);
    }

    @PostMapping("/activate")
    public ApiResponse<AiProfileView> activate(@Valid @RequestBody AiProfileActivateRequest request) {
        return ApiResponse.ok(aiProfileService.activate(UserContext.requireUserId(), request.providerName()));
    }

    @PostMapping("/{id:\\d+}/test")
    public ApiResponse<ConnectivityTestView> test(@PathVariable Long id) {
        return ApiResponse.ok(aiProfileService.test(UserContext.requireUserId(), id));
    }

    /** 未保存表单的即时测试连接：不落库，仅返回中文探测结果。 */
    @PostMapping("/test")
    public ApiResponse<ConnectivityTestView> testDraft(@Valid @RequestBody AiProfileRequest request) {
        return ApiResponse.ok(aiProfileService.testDraft(UserContext.requireUserId(), request));
    }
}
