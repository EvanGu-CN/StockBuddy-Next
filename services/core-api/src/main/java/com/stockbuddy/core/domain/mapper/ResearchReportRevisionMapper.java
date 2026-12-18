package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.ResearchReportRevision;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ResearchReportRevisionMapper extends BaseMapper<ResearchReportRevision> {

    @Select("SELECT COALESCE(MAX(revision_no), 0) FROM research_report_revisions WHERE report_id = #{reportId}")
    int maxRevisionNo(@Param("reportId") Long reportId);
}
