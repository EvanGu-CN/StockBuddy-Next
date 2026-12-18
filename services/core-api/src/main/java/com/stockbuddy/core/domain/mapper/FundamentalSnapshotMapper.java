package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.FundamentalSnapshot;
import com.stockbuddy.core.domain.projection.FundamentalReportDateRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface FundamentalSnapshotMapper extends BaseMapper<FundamentalSnapshot> {

    /**
     * Newest report date per {@code (market, secid)} in one query (F-06 finance review).
     * Several report types can share a date, so duplicates are expected and harmlessly
     * collapsed by the caller.
     */
    @Select("SELECT f.market, f.secid, f.report_date FROM fundamental_snapshots f"
            + " JOIN (SELECT market, secid, MAX(report_date) AS max_date FROM fundamental_snapshots"
            + "       GROUP BY market, secid) latest"
            + " ON latest.market = f.market AND latest.secid = f.secid AND latest.max_date = f.report_date")
    List<FundamentalReportDateRow> selectLatestReportDates();
}
