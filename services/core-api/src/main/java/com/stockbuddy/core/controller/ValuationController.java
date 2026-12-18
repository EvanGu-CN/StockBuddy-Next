package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.ApplyValuationRequest;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.controller.dto.StockView;
import com.stockbuddy.core.controller.dto.ValuationBatchRequest;
import com.stockbuddy.core.controller.dto.ValuationView;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.ReferenceApplyService;
import com.stockbuddy.core.service.ValuationService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v2/valuations")
public class ValuationController {

    private final ValuationService valuationService;
    private final ReferenceApplyService referenceApplyService;

    public ValuationController(ValuationService valuationService, ReferenceApplyService referenceApplyService) {
        this.valuationService = valuationService;
        this.referenceApplyService = referenceApplyService;
    }

    @PostMapping("/batches")
    public ApiResponse<BatchView> createBatch(@Valid @RequestBody ValuationBatchRequest request) {
        return ApiResponse.ok(valuationService.createBatch(UserContext.requireUserId(), request));
    }

    @GetMapping("/{market}/{secid}")
    public ApiResponse<List<ValuationView>> list(@PathVariable String market, @PathVariable String secid) {
        return ApiResponse.ok(valuationService.listValuations(UserContext.requireUserId(), market, secid));
    }

    @PostMapping("/apply")
    public ApiResponse<StockView> apply(@Valid @RequestBody ApplyValuationRequest request) {
        return ApiResponse.ok(referenceApplyService.apply(UserContext.requireUserId(),
                request.valuationId(), request.stockId()));
    }
}
