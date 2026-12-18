package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.AiJobStep;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface AiJobStepMapper extends BaseMapper<AiJobStep> {

    @Select("SELECT * FROM ai_job_steps WHERE job_id = #{jobId} ORDER BY step_no ASC")
    List<AiJobStep> selectByJob(@Param("jobId") String jobId);

    @Select("SELECT * FROM ai_job_steps WHERE job_id = #{jobId} AND step_no = #{stepNo}")
    AiJobStep selectOne(@Param("jobId") String jobId, @Param("stepNo") int stepNo);

    @Update("UPDATE ai_job_steps SET status = #{status}, output_json = #{outputJson},"
            + " finished_at = #{finishedAt} WHERE job_id = #{jobId} AND step_no = #{stepNo}")
    int updateStep(@Param("jobId") String jobId, @Param("stepNo") int stepNo,
                   @Param("status") String status, @Param("outputJson") String outputJson,
                   @Param("finishedAt") LocalDateTime finishedAt);
}
