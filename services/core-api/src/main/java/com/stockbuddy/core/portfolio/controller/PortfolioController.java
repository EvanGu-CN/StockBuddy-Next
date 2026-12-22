package com.stockbuddy.core.portfolio.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.portfolio.domain.CashAccountView;
import com.stockbuddy.core.portfolio.domain.CashUpdateRequest;
import com.stockbuddy.core.portfolio.domain.HoldingUpsertRequest;
import com.stockbuddy.core.portfolio.domain.HoldingView;
import com.stockbuddy.core.portfolio.domain.PortfolioSummaryView;
import com.stockbuddy.core.portfolio.domain.TransactionRequest;
import com.stockbuddy.core.portfolio.domain.TransactionView;
import com.stockbuddy.core.portfolio.service.PortfolioLedgerService;
import com.stockbuddy.core.portfolio.service.PortfolioService;
import com.stockbuddy.core.security.UserContext;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Holdings and per-currency cash (H-01). New domain routes; the frozen watchlist contract
 * is untouched.
 */
@RestController
@RequestMapping("/api/v2/holdings")
public class PortfolioController {

    private final PortfolioService portfolioService;
    private final PortfolioLedgerService ledgerService;

    public PortfolioController(PortfolioService portfolioService, PortfolioLedgerService ledgerService) {
        this.portfolioService = portfolioService;
        this.ledgerService = ledgerService;
    }

    @GetMapping("/cash")
    public ApiResponse<List<CashAccountView>> cash() {
        return ApiResponse.ok(portfolioService.cash(UserContext.requireUserId()));
    }

    @PutMapping("/cash")
    public ApiResponse<CashAccountView> saveCash(@Valid @RequestBody CashUpdateRequest request) {
        return ApiResponse.ok(portfolioService.saveCash(UserContext.requireUserId(), request));
    }

    @GetMapping
    public ApiResponse<List<HoldingView>> list(
            @RequestParam(name = "includeClosed", defaultValue = "false") boolean includeClosed) {
        return ApiResponse.ok(portfolioService.listHoldings(UserContext.requireUserId(), includeClosed));
    }

    @PostMapping
    public ApiResponse<HoldingView> create(@Valid @RequestBody HoldingUpsertRequest request) {
        return ApiResponse.ok(portfolioService.createHolding(UserContext.requireUserId(), request));
    }

    @PutMapping("/{id}")
    public ApiResponse<HoldingView> update(@PathVariable Long id,
                                           @Valid @RequestBody HoldingUpsertRequest request) {
        return ApiResponse.ok(portfolioService.updateHolding(UserContext.requireUserId(), id, request));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        portfolioService.deleteHolding(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    // ------------------------------------------------------------ ledger (H-02)

    @GetMapping("/transactions")
    public ApiResponse<List<TransactionView>> transactions(
            @RequestParam(name = "holdingId", required = false) Long holdingId) {
        return ApiResponse.ok(ledgerService.listTransactions(UserContext.requireUserId(), holdingId));
    }

    @PostMapping("/transactions")
    public ApiResponse<TransactionView> createTransaction(@Valid @RequestBody TransactionRequest request) {
        return ApiResponse.ok(ledgerService.createTransaction(UserContext.requireUserId(), request));
    }

    @PutMapping("/transactions/{id}")
    public ApiResponse<TransactionView> updateTransaction(@PathVariable Long id,
                                                          @Valid @RequestBody TransactionRequest request) {
        return ApiResponse.ok(ledgerService.updateTransaction(UserContext.requireUserId(), id, request));
    }

    @DeleteMapping("/transactions/{id}")
    public ApiResponse<Void> deleteTransaction(@PathVariable Long id) {
        ledgerService.deleteTransaction(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    @PostMapping("/rebuild")
    public ApiResponse<List<HoldingView>> rebuild() {
        return ApiResponse.ok(ledgerService.rebuild(UserContext.requireUserId()));
    }

    @GetMapping("/summary")
    public ApiResponse<PortfolioSummaryView> summary() {
        return ApiResponse.ok(ledgerService.summary(UserContext.requireUserId()));
    }
}
