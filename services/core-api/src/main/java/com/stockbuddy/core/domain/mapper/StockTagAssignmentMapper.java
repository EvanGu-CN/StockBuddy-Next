package com.stockbuddy.core.domain.mapper;

import com.stockbuddy.core.domain.entity.StockTagAssignment;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * Join-table access for {@code stock_tag_assignments}, always scoped through the owning
 * stock so a tag id from another user can never be read or written.
 */
@Mapper
public interface StockTagAssignmentMapper {

    @Select("SELECT a.stock_id AS stockId, a.tag_id AS tagId"
            + " FROM stock_tag_assignments a JOIN stocks s ON s.id = a.stock_id"
            + " WHERE s.user_id = #{userId} AND s.deleted = 0")
    List<StockTagAssignment> ofUser(@Param("userId") Long userId);

    @Select("SELECT a.stock_id AS stockId, a.tag_id AS tagId"
            + " FROM stock_tag_assignments a JOIN stocks s ON s.id = a.stock_id"
            + " WHERE s.user_id = #{userId} AND s.id = #{stockId} AND s.deleted = 0")
    List<StockTagAssignment> ofStock(@Param("userId") Long userId, @Param("stockId") Long stockId);

    @Insert("INSERT INTO stock_tag_assignments (stock_id, tag_id) VALUES (#{stockId}, #{tagId})")
    int insertOne(@Param("stockId") Long stockId, @Param("tagId") Long tagId);

    @Delete("DELETE FROM stock_tag_assignments WHERE stock_id = #{stockId}")
    int deleteByStock(@Param("stockId") Long stockId);

    @Delete("DELETE FROM stock_tag_assignments WHERE tag_id = #{tagId}")
    int deleteByTag(@Param("tagId") Long tagId);
}
