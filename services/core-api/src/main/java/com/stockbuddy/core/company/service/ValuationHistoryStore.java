package com.stockbuddy.core.company.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.company.config.CompanyProperties;
import com.stockbuddy.core.domain.entity.ValuationSnapshot;
import com.stockbuddy.core.domain.mapper.ValuationSnapshotMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Local persistence for the daily PE/PB series.
 *
 * <p>A refresh rewrites one window inside a single transaction (delete + chunked insert),
 * so a reader never sees a duplicated or half-written trade date and the series stays a
 * faithful copy of the upstream data.
 */
@Service
public class ValuationHistoryStore {

    private static final int CHUNK_SIZE = 200;

    private final ValuationSnapshotMapper snapshotMapper;
    private final CompanyProperties properties;

    public ValuationHistoryStore(ValuationSnapshotMapper snapshotMapper, CompanyProperties properties) {
        this.snapshotMapper = snapshotMapper;
        this.properties = properties;
    }

    public List<ValuationSnapshot> load(String market, String secid, LocalDate cutoff) {
        return snapshotMapper.selectList(new LambdaQueryWrapper<ValuationSnapshot>()
                .eq(ValuationSnapshot::getMarket, market)
                .eq(ValuationSnapshot::getSecid, secid)
                .ge(ValuationSnapshot::getTradeDate, cutoff)
                .orderByDesc(ValuationSnapshot::getTradeDate));
    }

    @Transactional
    public void replaceWindow(String market, String secid, List<ValuationSnapshot> rows) {
        if (rows.isEmpty()) {
            return;
        }
        LocalDate cutoff = rows.stream()
                .map(ValuationSnapshot::getTradeDate)
                .filter(java.util.Objects::nonNull)
                .min(LocalDate::compareTo)
                .orElse(null);
        if (cutoff == null) {
            return;
        }
        snapshotMapper.deleteWindow(market, secid, cutoff);

        LocalDateTime now = LocalDateTime.now();
        List<ValuationSnapshot> chunk = new ArrayList<>(CHUNK_SIZE);
        for (ValuationSnapshot row : rows) {
            row.setId(null);
            row.setCreatedAt(now);
            chunk.add(row);
            if (chunk.size() >= CHUNK_SIZE) {
                snapshotMapper.insertBatch(chunk);
                chunk = new ArrayList<>(CHUNK_SIZE);
            }
        }
        if (!chunk.isEmpty()) {
            snapshotMapper.insertBatch(chunk);
        }
    }

    /** True when the newest persisted row was written within the configured TTL. */
    public boolean fresh(List<ValuationSnapshot> rows) {
        if (rows.isEmpty()) {
            return false;
        }
        LocalDateTime newest = rows.stream()
                .map(ValuationSnapshot::getCreatedAt)
                .filter(java.util.Objects::nonNull)
                .max(LocalDateTime::compareTo)
                .orElse(null);
        return newest != null
                && !newest.isBefore(LocalDateTime.now().minusHours(properties.getValuationHistoryTtlHours()));
    }
}
