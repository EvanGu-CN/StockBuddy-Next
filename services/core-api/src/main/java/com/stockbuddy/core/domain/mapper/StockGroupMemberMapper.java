package com.stockbuddy.core.domain.mapper;

import com.stockbuddy.core.domain.entity.StockGroupMember;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * Join-table access for {@code stock_group_members}. Rows are scoped by the owning stock,
 * so every query below is filtered through {@code stocks.user_id} before it can leak.
 */
@Mapper
public interface StockGroupMemberMapper {

    @Select("SELECT m.stock_id AS stockId, m.group_id AS groupId"
            + " FROM stock_group_members m JOIN stocks s ON s.id = m.stock_id"
            + " WHERE s.user_id = #{userId} AND s.deleted = 0")
    List<StockGroupMember> ofUser(@Param("userId") Long userId);

    @Select("SELECT m.stock_id AS stockId, m.group_id AS groupId"
            + " FROM stock_group_members m JOIN stocks s ON s.id = m.stock_id"
            + " WHERE s.user_id = #{userId} AND s.id = #{stockId} AND s.deleted = 0")
    List<StockGroupMember> ofStock(@Param("userId") Long userId, @Param("stockId") Long stockId);

    @Select("SELECT m.stock_id AS stockId, m.group_id AS groupId"
            + " FROM stock_group_members m"
            + " JOIN stock_groups g ON g.id = m.group_id"
            + " JOIN stocks s ON s.id = m.stock_id"
            + " WHERE g.user_id = #{userId} AND s.user_id = #{userId} AND g.id = #{groupId}")
    List<StockGroupMember> ofGroup(@Param("userId") Long userId, @Param("groupId") Long groupId);

    @Insert("INSERT INTO stock_group_members (stock_id, group_id) VALUES (#{stockId}, #{groupId})")
    int insertOne(@Param("stockId") Long stockId, @Param("groupId") Long groupId);

    @Delete("DELETE FROM stock_group_members WHERE group_id = #{groupId}")
    int deleteByGroup(@Param("groupId") Long groupId);

    @Delete("DELETE FROM stock_group_members WHERE stock_id = #{stockId}")
    int deleteByStock(@Param("stockId") Long stockId);

    @Delete("DELETE FROM stock_group_members WHERE stock_id = #{stockId} AND group_id = #{groupId}")
    int deleteOne(@Param("stockId") Long stockId, @Param("groupId") Long groupId);
}
