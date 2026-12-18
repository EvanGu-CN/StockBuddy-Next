package com.stockbuddy.core.domain.mapper;

import com.stockbuddy.core.domain.entity.ResearchReportLink;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * Composite-key join table: explicit SQL only (no MyBatis-Plus single-id operations).
 */
@Mapper
public interface ResearchReportLinkMapper {

    @Insert("INSERT INTO research_report_links (report_id, target_type, target_id)"
            + " VALUES (#{reportId}, #{targetType}, #{targetId})")
    int insertOne(@Param("reportId") Long reportId,
                  @Param("targetType") String targetType,
                  @Param("targetId") String targetId);

    @Select("SELECT report_id AS reportId, target_type AS targetType, target_id AS targetId"
            + " FROM research_report_links WHERE report_id = #{reportId}")
    List<ResearchReportLink> selectByReport(@Param("reportId") Long reportId);

    @Delete("DELETE FROM research_report_links WHERE report_id = #{reportId}")
    int deleteByReport(@Param("reportId") Long reportId);
}
