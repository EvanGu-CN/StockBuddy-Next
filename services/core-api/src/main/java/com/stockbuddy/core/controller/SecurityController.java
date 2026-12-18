package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.SecurityDrillView;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.SecurityDrillService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * O-06：安全演练入口。需要登录；演练只使用固定样本，不读写用户私有数据。
 */
@RestController
@RequestMapping("/api/v2/security")
public class SecurityController {

    private final SecurityDrillService securityDrillService;

    public SecurityController(SecurityDrillService securityDrillService) {
        this.securityDrillService = securityDrillService;
    }

    @PostMapping("/drills/{drill}")
    public ApiResponse<SecurityDrillView> run(@PathVariable String drill) {
        UserContext.requireUserId();
        return ApiResponse.ok(securityDrillService.run(drill));
    }
}
