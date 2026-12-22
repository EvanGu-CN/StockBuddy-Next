package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.ConnectivityTestView;
import com.stockbuddy.core.controller.dto.SearchProfileRequest;
import com.stockbuddy.core.controller.dto.SearchProfileUpdateRequest;
import com.stockbuddy.core.controller.dto.SearchProfileView;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.SearchProfileService;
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
@RequestMapping("/api/v2/settings/search-profiles")
public class SearchProfileController {

    private final SearchProfileService searchProfileService;

    public SearchProfileController(SearchProfileService searchProfileService) {
        this.searchProfileService = searchProfileService;
    }

    @GetMapping
    public ApiResponse<List<SearchProfileView>> list() {
        return ApiResponse.ok(searchProfileService.list(UserContext.requireUserId()));
    }

    @PostMapping
    public ApiResponse<SearchProfileView> save(@Valid @RequestBody SearchProfileRequest request) {
        return ApiResponse.ok(searchProfileService.save(UserContext.requireUserId(), request));
    }

    @PutMapping("/{id:\\d+}")
    public ApiResponse<SearchProfileView> update(@PathVariable Long id,
                                                 @Valid @RequestBody SearchProfileUpdateRequest request) {
        return ApiResponse.ok(searchProfileService.update(UserContext.requireUserId(), id, request));
    }

    @PostMapping("/{id:\\d+}/activate")
    public ApiResponse<SearchProfileView> activate(@PathVariable Long id) {
        return ApiResponse.ok(searchProfileService.activate(UserContext.requireUserId(), id));
    }

    @PostMapping("/{id:\\d+}/deactivate")
    public ApiResponse<SearchProfileView> deactivate(@PathVariable Long id) {
        return ApiResponse.ok(searchProfileService.deactivate(UserContext.requireUserId(), id));
    }

    @DeleteMapping("/{id:\\d+}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        searchProfileService.delete(UserContext.requireUserId(), id);
        return ApiResponse.ok(null);
    }

    @PostMapping("/{id:\\d+}/test")
    public ApiResponse<ConnectivityTestView> test(@PathVariable Long id) {
        return ApiResponse.ok(searchProfileService.test(UserContext.requireUserId(), id));
    }

    /** 未保存表单的即时测试连接：不落库，仅返回中文探测结果。 */
    @PostMapping("/test")
    public ApiResponse<ConnectivityTestView> testDraft(@Valid @RequestBody SearchProfileRequest request) {
        return ApiResponse.ok(searchProfileService.testDraft(UserContext.requireUserId(), request));
    }
}
