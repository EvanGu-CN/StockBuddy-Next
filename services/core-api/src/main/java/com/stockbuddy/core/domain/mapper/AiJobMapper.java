package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.AiJob;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface AiJobMapper extends BaseMapper<AiJob> {

    @Select("SELECT * FROM ai_jobs WHERE idempotency_key = #{key}")
    AiJob selectByIdempotencyKey(@Param("key") String key);

    @Select("SELECT * FROM ai_jobs WHERE job_id = #{jobId} FOR UPDATE")
    AiJob selectForUpdate(@Param("jobId") String jobId);

    @Update("UPDATE ai_jobs SET status = 'RUNNING', started_at = COALESCE(started_at, CURRENT_TIMESTAMP),"
            + " heartbeat_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP"
            + " WHERE job_id = #{jobId} AND status = 'QUEUED'")
    int markRunning(@Param("jobId") String jobId);

    @Update("UPDATE ai_jobs SET progress_current = #{current}, progress_total = #{total},"
            + " progress_text = #{text}, heartbeat_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP"
            + " WHERE job_id = #{jobId} AND status IN ('QUEUED', 'RUNNING', 'CANCELLING')")
    int touchProgress(@Param("jobId") String jobId, @Param("current") int current,
                      @Param("total") int total, @Param("text") String text);

    @Update("UPDATE ai_jobs SET status = #{status}, progress_current = #{current},"
            + " progress_total = #{total}, progress_text = #{text}, error_code = #{errorCode},"
            + " error_message = #{errorMessage}, heartbeat_at = CURRENT_TIMESTAMP,"
            + " finished_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP"
            + " WHERE job_id = #{jobId} AND status IN ('QUEUED', 'RUNNING', 'CANCELLING')")
    int markTerminal(@Param("jobId") String jobId, @Param("status") String status,
                     @Param("current") int current, @Param("total") int total,
                     @Param("text") String text, @Param("errorCode") String errorCode,
                     @Param("errorMessage") String errorMessage);

    @Update("UPDATE ai_jobs SET status = 'CANCELLING', updated_at = CURRENT_TIMESTAMP"
            + " WHERE job_id = #{jobId} AND status IN ('QUEUED', 'RUNNING')")
    int markCancelling(@Param("jobId") String jobId);

    @Update("UPDATE ai_jobs SET result_type = #{resultType}, result_id = #{resultId},"
            + " updated_at = CURRENT_TIMESTAMP WHERE job_id = #{jobId}")
    int updateResult(@Param("jobId") String jobId, @Param("resultType") String resultType,
                     @Param("resultId") String resultId);

    @Update("UPDATE ai_jobs SET points_charged = 0, updated_at = CURRENT_TIMESTAMP WHERE job_id = #{jobId}")
    int clearPointsCharged(@Param("jobId") String jobId);

    @Select("SELECT * FROM ai_jobs WHERE status = 'RUNNING' AND ("
            + " (heartbeat_at IS NULL AND started_at IS NOT NULL AND started_at < #{cutoff})"
            + " OR heartbeat_at < #{cutoff})")
    List<AiJob> selectStaleRunning(@Param("cutoff") LocalDateTime cutoff);

    @Select("SELECT * FROM ai_jobs WHERE status = 'CANCELLING' AND ("
            + " (heartbeat_at IS NULL AND started_at IS NOT NULL AND started_at < #{cutoff})"
            + " OR heartbeat_at < #{cutoff})")
    List<AiJob> selectStaleCancelling(@Param("cutoff") LocalDateTime cutoff);
}
