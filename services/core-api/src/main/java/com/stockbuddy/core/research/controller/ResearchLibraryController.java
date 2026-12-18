package com.stockbuddy.core.research.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.research.domain.AddRevisionRequest;
import com.stockbuddy.core.research.domain.CreateReportRequest;
import com.stockbuddy.core.research.domain.ResearchLibraryItem;
import com.stockbuddy.core.research.domain.ResearchReportDetail;
import com.stockbuddy.core.research.domain.RevisionView;
import com.stockbuddy.core.research.domain.ValuationLibraryDetail;
import com.stockbuddy.core.research.service.ResearchLibraryService;
import com.stockbuddy.core.security.UserContext;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Research library (J-01). Additive to the frozen Phase C {@code /api/v2/research/runs}
 * routes: nothing here changes an existing path or payload.
 */
@RestController
@RequestMapping("/api/v2/research/reports")
public class ResearchLibraryController {

    private static final MediaType MARKDOWN = new MediaType("text", "markdown", StandardCharsets.UTF_8);

    private final ResearchLibraryService libraryService;

    public ResearchLibraryController(ResearchLibraryService libraryService) {
        this.libraryService = libraryService;
    }

    @GetMapping
    public ApiResponse<List<ResearchLibraryItem>> list(
            @RequestParam(name = "sourceType", required = false) String sourceType,
            @RequestParam(name = "market", required = false) String market,
            @RequestParam(name = "secid", required = false) String secid,
            @RequestParam(name = "q", required = false) String keyword,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return ApiResponse.ok(libraryService.list(UserContext.requireUserId(), sourceType, market,
                secid, keyword, limit));
    }

    @PostMapping
    public ApiResponse<ResearchReportDetail> create(@Valid @RequestBody CreateReportRequest request) {
        return ApiResponse.ok(libraryService.create(UserContext.requireUserId(), request));
    }

    @GetMapping("/{id}")
    public ApiResponse<ResearchReportDetail> detail(@PathVariable Long id) {
        return ApiResponse.ok(libraryService.detail(UserContext.requireUserId(), id));
    }

    /**
     * M-05 read-only valuation detail. Lives under its own literal path so the numeric
     * {@code /{id}} report routes keep their contract; ownership is enforced in the service.
     */
    @GetMapping("/valuation/{id}")
    public ApiResponse<ValuationLibraryDetail> valuationDetail(@PathVariable Long id) {
        return ApiResponse.ok(libraryService.valuationDetail(UserContext.requireUserId(), id));
    }

    @GetMapping("/valuation/{id}/download")
    public ResponseEntity<byte[]> downloadValuation(@PathVariable Long id) {
        ResearchLibraryService.DownloadPayload payload =
                libraryService.downloadValuation(UserContext.requireUserId(), id);
        return ResponseEntity.ok()
                .contentType(MARKDOWN)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + payload.filename() + "\"")
                .body(payload.content());
    }

    @PostMapping("/{id}/revisions")
    public ApiResponse<ResearchReportDetail> addRevision(@PathVariable Long id,
                                                         @Valid @RequestBody AddRevisionRequest request) {
        return ApiResponse.ok(libraryService.addRevision(UserContext.requireUserId(), id, request));
    }

    @GetMapping("/{id}/revisions")
    public ApiResponse<List<RevisionView>> revisions(@PathVariable Long id) {
        return ApiResponse.ok(libraryService.revisions(UserContext.requireUserId(), id));
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<byte[]> download(@PathVariable Long id) {
        ResearchLibraryService.DownloadPayload payload =
                libraryService.download(UserContext.requireUserId(), id);
        return ResponseEntity.ok()
                .contentType(MARKDOWN)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + payload.filename() + "\"")
                .body(payload.content());
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        libraryService.delete(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }
}
