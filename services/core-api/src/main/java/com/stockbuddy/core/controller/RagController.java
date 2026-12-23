package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.RagDocumentView;
import com.stockbuddy.core.controller.dto.RagSearchRequest;
import com.stockbuddy.core.controller.dto.RagSearchResponse;
import com.stockbuddy.core.controller.dto.RagSyncFilingsRequest;
import com.stockbuddy.core.controller.dto.RagSyncResultView;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.RagService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@RestController
@RequestMapping("/api/v2/rag")
public class RagController {

    private final RagService ragService;

    public RagController(RagService ragService) {
        this.ragService = ragService;
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<RagDocumentView> ingest(
            @RequestParam("file") MultipartFile file,
            @RequestParam String market,
            @RequestParam String secid,
            @RequestParam("stock_name") String stockName,
            @RequestParam String title,
            @RequestParam(name = "source_type", required = false) String sourceType,
            @RequestParam(name = "fiscal_period", required = false) String fiscalPeriod,
            @RequestParam(name = "source_url", required = false) String sourceUrl) {
        return ApiResponse.ok(ragService.ingest(UserContext.requireUserId(), market, secid,
                stockName, title, sourceType, fiscalPeriod, sourceUrl, file));
    }

    @GetMapping("/documents")
    public ApiResponse<List<RagDocumentView>> list() {
        return ApiResponse.ok(ragService.list(UserContext.requireUserId()));
    }

    @GetMapping("/documents/{docUid}")
    public ApiResponse<RagDocumentView> get(@PathVariable String docUid) {
        return ApiResponse.ok(ragService.get(UserContext.requireUserId(), docUid));
    }

    @PostMapping("/search")
    public ApiResponse<RagSearchResponse> search(@Valid @RequestBody RagSearchRequest request) {
        return ApiResponse.ok(ragService.search(UserContext.requireUserId(), request.query(),
                request.market(), request.secid(), request.topK()));
    }

    @PostMapping("/sync-filings")
    public ApiResponse<RagSyncResultView> syncFilings(@Valid @RequestBody RagSyncFilingsRequest request) {
        return ApiResponse.ok(ragService.syncFilings(UserContext.requireUserId(), request.market(),
                request.secid(), request.stockName(), request.maxDocs()));
    }
}
