package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.ValuationSnapshot;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface ValuationSnapshotMapper extends BaseMapper<ValuationSnapshot> {

    /**
     * Removes one window before a batch re-insert, so a refresh rewrites the series
     * atomically without ever leaving duplicate trade dates behind.
     */
    @Delete("DELETE FROM valuation_snapshots WHERE market = #{market} AND secid = #{secid}"
            + " AND trade_date >= #{cutoff}")
    int deleteWindow(@Param("market") String market, @Param("secid") String secid,
                     @Param("cutoff") LocalDate cutoff);

    @Insert("""
            <script>
            INSERT INTO valuation_snapshots
                (market, secid, trade_date, pe_ttm, pb, dividend_yield, source, created_at)
            VALUES
            <foreach collection="rows" item="row" separator=",">
                (#{row.market}, #{row.secid}, #{row.tradeDate}, #{row.peTtm}, #{row.pb},
                 #{row.dividendYield}, #{row.source}, #{row.createdAt})
            </foreach>
            </script>
            """)
    int insertBatch(@Param("rows") List<ValuationSnapshot> rows);
}
