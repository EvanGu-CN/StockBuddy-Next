package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.PointLedgerView;
import com.stockbuddy.core.controller.dto.PointSummary;
import com.stockbuddy.core.domain.entity.AiPointAccount;
import com.stockbuddy.core.domain.entity.AiPointLedger;
import com.stockbuddy.core.domain.mapper.AiPointAccountMapper;
import com.stockbuddy.core.domain.mapper.AiPointLedgerMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * 7-day rolling point quota with row-locked deductions and idempotent refunds.
 */
@Service
public class PointLedgerService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final AiPointAccountMapper accountMapper;
    private final AiPointLedgerMapper ledgerMapper;
    private final AiTaskItemMapper taskItemMapper;

    @Value("${stockbuddy.governance.weekly-points-limit:200}")
    private int weeklyLimit;

    public PointLedgerService(AiPointAccountMapper accountMapper,
                              AiPointLedgerMapper ledgerMapper,
                              AiTaskItemMapper taskItemMapper) {
        this.accountMapper = accountMapper;
        this.ledgerMapper = ledgerMapper;
        this.taskItemMapper = taskItemMapper;
    }

    /**
     * Loads the account with {@code SELECT ... FOR UPDATE}, creating it or rolling the
     * 7-day period over when needed.
     */
    @Transactional
    public AiPointAccount ensureAccountForUpdate(Long userId) {
        LocalDate today = LocalDate.now(ZONE);
        AiPointAccount account = accountMapper.selectForUpdate(userId);
        if (account == null) {
            AiPointAccount fresh = new AiPointAccount();
            fresh.setUserId(userId);
            fresh.setBalance(weeklyLimit);
            fresh.setPeriodStart(today);
            boolean inserted = false;
            try {
                accountMapper.insert(fresh);
                inserted = true;
            } catch (DuplicateKeyException ignored) {
                // another request created it concurrently; just lock the existing row
            }
            account = accountMapper.selectForUpdate(userId);
            if (account == null) {
                throw new BusinessException(ErrorCode.INTERNAL_ERROR, "积分账户初始化失败");
            }
            if (inserted) {
                recordLedger(userId, weeklyLimit, weeklyLimit, "WEEKLY_GRANT", null,
                        "weekly:" + userId + ":" + today, "首次开通 7 天积分周期");
            }
            return account;
        }
        if (!today.isBefore(account.getPeriodStart().plusDays(7))) {
            int oldBalance = account.getBalance();
            accountMapper.updateBalance(userId, weeklyLimit, today);
            account.setBalance(weeklyLimit);
            account.setPeriodStart(today);
            recordLedger(userId, weeklyLimit - oldBalance, weeklyLimit, "PERIOD_RESET", null,
                    "reset:" + userId + ":" + today, "7 天周期重置，额度恢复至 " + weeklyLimit);
        }
        return account;
    }

    @Transactional
    public int charge(Long userId, int points, String refId, String idempotencyKey, boolean byok) {
        return charge(userId, points, refId, idempotencyKey, byok, "BATCH_CHARGE",
                "AI 估值扣费 " + points + " 积分", LedgerContext.NONE);
    }

    /**
     * Job charge uses the same row-locked quota path but records {@code JOB_CHARGE}, so the
     * ledger can distinguish fan-out batch charges from single-instance job charges.
     */
    @Transactional
    public int chargeJob(Long userId, int points, String jobId, boolean byok) {
        return chargeJob(userId, points, jobId, byok, LedgerContext.NONE);
    }

    @Transactional
    public int chargeJob(Long userId, int points, String jobId, boolean byok, LedgerContext context) {
        return charge(userId, points, jobId, "JOB_CHARGE:" + jobId, byok, "JOB_CHARGE",
                "AI 任务扣费 " + points + " 积分", context);
    }

    @Transactional
    public int charge(Long userId, int points, String refId, String idempotencyKey,
                      boolean byok, String action, String detail) {
        return charge(userId, points, refId, idempotencyKey, byok, action, detail, LedgerContext.NONE);
    }

    @Transactional
    public int charge(Long userId, int points, String refId, String idempotencyKey,
                      boolean byok, String action, String detail, LedgerContext context) {
        if (byok || points <= 0) {
            // BYOK consumes the user's own key: zero charge, zero ledger noise
            return 0;
        }
        if (ledgerExists(idempotencyKey)) {
            return 0;
        }
        AiPointAccount account = ensureAccountForUpdate(userId);
        if (account.getBalance() < points) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_POINTS,
                    "积分不足：需要 " + points + "，剩余 " + account.getBalance());
        }
        int newBalance = account.getBalance() - points;
        accountMapper.updateBalance(userId, newBalance, account.getPeriodStart());
        recordLedger(userId, -points, newBalance, action, refId, idempotencyKey, detail, context);
        return points;
    }

    /**
     * Idempotent refund: {@code ai_task_items.refunded} CAS guards the transition and the
     * ledger idempotency key guards double crediting. The refunded balance never exceeds
     * the current 7-day quota ceiling.
     *
     * @return true when this call performed the refund, false when it was already refunded
     */
    @Transactional
    public boolean refundItemIdempotently(Long userId, Long taskItemId, int points, String idempotencyKey) {
        return refundItemIdempotently(userId, taskItemId, points, idempotencyKey, null, LedgerContext.NONE);
    }

    @Transactional
    public boolean refundItemIdempotently(Long userId, Long taskItemId, int points,
                                          String idempotencyKey, String customDetail) {
        return refundItemIdempotently(userId, taskItemId, points, idempotencyKey, customDetail, LedgerContext.NONE);
    }

    @Transactional
    public boolean refundItemIdempotently(Long userId, Long taskItemId, int points,
                                          String idempotencyKey, String customDetail,
                                          LedgerContext context) {
        if (ledgerExists(idempotencyKey)) {
            return false;
        }
        int updated = taskItemMapper.markRefunded(taskItemId);
        if (updated == 0) {
            return false;
        }
        AiPointAccount account = ensureAccountForUpdate(userId);
        int capped = Math.min(account.getBalance() + Math.max(points, 0), weeklyLimit);
        int delta = capped - account.getBalance();
        if (delta > 0) {
            accountMapper.updateBalance(userId, capped, account.getPeriodStart());
        }
        String detail = (customDetail != null && !customDetail.isBlank())
                ? customDetail
                : "任务失败/取消退款 " + delta + " 积分";
        recordLedger(userId, delta, capped, "ITEM_REFUND", String.valueOf(taskItemId), idempotencyKey, detail, context);
        return true;
    }

    @Transactional
    public boolean refundJobIdempotently(Long userId, String jobId, int points, String idempotencyKey) {
        return refundJobIdempotently(userId, jobId, points, idempotencyKey, null, LedgerContext.NONE);
    }

    @Transactional
    public boolean refundJobIdempotently(Long userId, String jobId, int points,
                                         String idempotencyKey, String customDetail) {
        return refundJobIdempotently(userId, jobId, points, idempotencyKey, customDetail, LedgerContext.NONE);
    }

    @Transactional
    public boolean refundJobIdempotently(Long userId, String jobId, int points,
                                         String idempotencyKey, String customDetail,
                                         LedgerContext context) {
        if (points <= 0 || ledgerExists(idempotencyKey)) {
            return false;
        }
        AiPointAccount account = ensureAccountForUpdate(userId);
        int capped = Math.min(account.getBalance() + points, weeklyLimit);
        int delta = capped - account.getBalance();
        if (delta > 0) {
            accountMapper.updateBalance(userId, capped, account.getPeriodStart());
        }
        String detail = (customDetail != null && !customDetail.isBlank())
                ? customDetail
                : "AI 任务失败/取消退款 " + delta + " 积分";
        recordLedger(userId, delta, capped, "JOB_REFUND", jobId, idempotencyKey, detail, context);
        return true;
    }

    @Transactional
    public PointSummary summary(Long userId) {        AiPointAccount account = ensureAccountForUpdate(userId);
        return new PointSummary(account.getBalance(), account.getPeriodStart(),
                account.getPeriodStart().plusDays(7).minusDays(1), weeklyLimit);
    }

    public List<PointLedgerView> recentLedger(Long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        List<AiPointLedger> rows = ledgerMapper.selectList(new LambdaQueryWrapper<AiPointLedger>()
                .eq(AiPointLedger::getUserId, userId)
                .orderByDesc(AiPointLedger::getCreatedAt)
                .orderByDesc(AiPointLedger::getId)
                .last("LIMIT " + safeLimit));
        return rows.stream()
                .map(row -> new PointLedgerView(row.getId(), row.getChangePoints(), row.getBalanceAfter(),
                        row.getAction(), row.getRefId(), row.getDetail(), row.getCreatedAt(),
                        row.getFeature(), row.getStockName(), row.getMarket(), row.getSecid(),
                        row.getConversationId(), row.getTaskId(), row.getContextTitle()))
                .toList();
    }

    /**
     * M-06 read-only refund probe for a job: {@code ai_jobs} has no refunded column, so the
     * ledger row written by {@link #refundJobIdempotently} is the single source of truth.
     */
    public boolean isJobRefunded(Long userId, String jobId) {
        Long count = ledgerMapper.selectCount(new LambdaQueryWrapper<AiPointLedger>()
                .eq(AiPointLedger::getUserId, userId)
                .eq(AiPointLedger::getAction, "JOB_REFUND")
                .eq(AiPointLedger::getRefId, jobId));
        return count != null && count > 0;
    }

    private boolean ledgerExists(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return false;
        }
        Long count = ledgerMapper.selectCount(new LambdaQueryWrapper<AiPointLedger>()
                .eq(AiPointLedger::getIdempotencyKey, idempotencyKey));
        return count != null && count > 0;
    }

    private void recordLedger(Long userId, int changePoints, int balanceAfter, String action,
                              String refId, String idempotencyKey, String detail) {
        recordLedger(userId, changePoints, balanceAfter, action, refId, idempotencyKey, detail, LedgerContext.NONE);
    }

    private void recordLedger(Long userId, int changePoints, int balanceAfter, String action,
                              String refId, String idempotencyKey, String detail, LedgerContext context) {
        AiPointLedger ledger = new AiPointLedger();
        ledger.setUserId(userId);
        ledger.setChangePoints(changePoints);
        ledger.setBalanceAfter(balanceAfter);
        ledger.setAction(action);
        ledger.setRefId(refId);
        ledger.setIdempotencyKey(idempotencyKey);
        ledger.setDetail(detail);
        LedgerContext ctx = context == null ? LedgerContext.NONE : context;
        ledger.setFeature(ctx.feature());
        ledger.setStockName(ctx.stockName());
        ledger.setMarket(ctx.market());
        ledger.setSecid(ctx.secid());
        ledger.setConversationId(ctx.conversationId());
        ledger.setTaskId(ctx.taskId());
        ledger.setContextTitle(ctx.contextTitle());
        ledgerMapper.insert(ledger);
    }

    /** 积分流水上下文：功能、标的与会话/任务关联（历史流水为空，不伪造链接）。 */
    public record LedgerContext(String feature, String stockName, String market, String secid,
                                Long conversationId, String taskId, String contextTitle) {
        public static final LedgerContext NONE = new LedgerContext(null, null, null, null, null, null, null);
    }

    public static String jobFeatureLabel(String jobType) {
        return switch (jobType == null ? "" : jobType) {
            case "HOLDING_HEALTH" -> "持仓体检";
            case "DISCOVERY_SCOPE" -> "主题范围";
            case "DISCOVERY_RUN" -> "主题选股";
            case "OVERVIEW_DIGEST" -> "资讯解读";
            case "RESEARCH_RUN", "RESEARCH" -> "深度研报";
            default -> "AI 任务";
        };
    }
}
