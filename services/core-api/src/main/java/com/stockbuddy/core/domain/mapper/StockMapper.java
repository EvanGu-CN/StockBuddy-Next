package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.Stock;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface StockMapper extends BaseMapper<Stock> {

    /**
     * Logical delete into the recycle bin. Written as explicit SQL because the active
     * uniqueness key includes {@code active_flag}: moving it to NULL is what lets the same
     * (user_id, market, secid) be trashed repeatedly without a duplicate-key error.
     */
    @Update("UPDATE stocks SET deleted = 1, active_flag = NULL, deleted_at = NOW()"
            + " WHERE id = #{id} AND user_id = #{userId} AND deleted = 0")
    int softDeleteOwned(@Param("userId") Long userId, @Param("id") Long id);

    /**
     * Restores a recycle-bin row. The caller has already checked that no active row exists
     * for the same natural key, so flipping active_flag back to 1 cannot violate the key.
     */
    @Update("UPDATE stocks SET deleted = 0, active_flag = 1, deleted_at = NULL"
            + " WHERE id = #{id} AND user_id = #{userId} AND deleted = 1")
    int restoreFromTrashOwned(@Param("userId") Long userId, @Param("id") Long id);

    /**
     * Physical delete, only ever applied to a row already sitting in the caller's recycle bin.
     */
    @Delete("DELETE FROM stocks WHERE id = #{id} AND user_id = #{userId} AND deleted = 1")
    int purgeOwned(@Param("userId") Long userId, @Param("id") Long id);

    /**
     * Recycle-bin rows of one user. Custom SQL bypasses the MyBatis-Plus logic-delete filter
     * on purpose — the trash endpoint is the only place allowed to read {@code deleted = 1}.
     */
    @Select("SELECT * FROM stocks WHERE user_id = #{userId} AND deleted = 1"
            + " ORDER BY deleted_at DESC, id DESC")
    List<Stock> selectTrash(@Param("userId") Long userId);

    @Select("SELECT * FROM stocks WHERE id = #{id} AND user_id = #{userId} AND deleted = 1")
    Stock selectTrashById(@Param("userId") Long userId, @Param("id") Long id);

    @Select("SELECT COUNT(*) FROM stocks WHERE user_id = #{userId} AND market = #{market}"
            + " AND secid = #{secid} AND deleted = 0")
    int countActive(@Param("userId") Long userId, @Param("market") String market,
                    @Param("secid") String secid);
}
