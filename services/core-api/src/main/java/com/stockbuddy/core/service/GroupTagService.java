package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.GroupRequest;
import com.stockbuddy.core.controller.dto.GroupView;
import com.stockbuddy.core.controller.dto.StockTaxonomy;
import com.stockbuddy.core.controller.dto.TagRequest;
import com.stockbuddy.core.controller.dto.TagView;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.entity.StockGroup;
import com.stockbuddy.core.domain.entity.StockGroupMember;
import com.stockbuddy.core.domain.entity.StockTag;
import com.stockbuddy.core.domain.entity.StockTagAssignment;
import com.stockbuddy.core.domain.mapper.StockGroupMapper;
import com.stockbuddy.core.domain.mapper.StockGroupMemberMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.domain.mapper.StockTagAssignmentMapper;
import com.stockbuddy.core.domain.mapper.StockTagMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Watchlist groups and tags (design doc §5.2 V5, F-01).
 *
 * <p>Every read and write is bound to the caller's {@code user_id}: a group, tag or stock
 * owned by somebody else answers {@code 404}, never {@code 403} with existence leaked.
 * Group names and tag names are unique per user, so a duplicate answers {@code 409}.
 *
 * <p>Both relations are many-to-many and independent: one stock can sit in several groups
 * and carry several tags, and deleting a group only removes its membership rows.
 */
@Service
public class GroupTagService {

    private static final int MAX_GROUP_NAME = 40;
    private static final int MAX_TAG_NAME = 20;
    private static final int MAX_COLOR = 16;
    private static final int MAX_MEMBERS_PER_CALL = 200;

    private final StockGroupMapper groupMapper;
    private final StockTagMapper tagMapper;
    private final StockGroupMemberMapper memberMapper;
    private final StockTagAssignmentMapper assignmentMapper;
    private final StockMapper stockMapper;

    public GroupTagService(StockGroupMapper groupMapper, StockTagMapper tagMapper,
                           StockGroupMemberMapper memberMapper, StockTagAssignmentMapper assignmentMapper,
                           StockMapper stockMapper) {
        this.groupMapper = groupMapper;
        this.tagMapper = tagMapper;
        this.memberMapper = memberMapper;
        this.assignmentMapper = assignmentMapper;
        this.stockMapper = stockMapper;
    }

    // ------------------------------------------------------------------ groups

    public List<GroupView> listGroups(Long userId) {
        List<StockGroup> groups = groupMapper.selectList(new LambdaQueryWrapper<StockGroup>()
                .eq(StockGroup::getUserId, userId)
                .orderByAsc(StockGroup::getSortOrder)
                .orderByAsc(StockGroup::getId));
        Map<Long, Integer> counts = groupCounts(userId);
        return groups.stream()
                .map(group -> toView(group, counts.getOrDefault(group.getId(), 0)))
                .toList();
    }

    @Transactional
    public GroupView createGroup(Long userId, GroupRequest request) {
        String name = requireName(request == null ? null : request.name(), MAX_GROUP_NAME, "分组名称");
        ensureGroupNameFree(userId, name, null);

        StockGroup group = new StockGroup();
        group.setUserId(userId);
        group.setName(name);
        group.setSortOrder(request.sortOrder() == null ? 0 : request.sortOrder());
        try {
            groupMapper.insert(group);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "分组名称已存在");
        }
        return toView(group, 0);
    }

    @Transactional
    public GroupView updateGroup(Long userId, Long groupId, GroupRequest request) {
        StockGroup group = loadOwnedGroup(userId, groupId);
        if (request != null && request.name() != null && !request.name().isBlank()) {
            String name = requireName(request.name(), MAX_GROUP_NAME, "分组名称");
            ensureGroupNameFree(userId, name, groupId);
            group.setName(name);
        }
        if (request != null && request.sortOrder() != null) {
            group.setSortOrder(request.sortOrder());
        }
        try {
            groupMapper.updateById(group);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "分组名称已存在");
        }
        return toView(group, groupCounts(userId).getOrDefault(groupId, 0));
    }

    @Transactional
    public void deleteGroup(Long userId, Long groupId) {
        loadOwnedGroup(userId, groupId);
        memberMapper.deleteByGroup(groupId);
        groupMapper.deleteById(groupId);
    }

    @Transactional
    public GroupView addMembers(Long userId, Long groupId, List<Long> stockIds) {
        loadOwnedGroup(userId, groupId);
        List<Long> wanted = distinctIds(stockIds);
        for (Long stockId : wanted) {
            loadOwnedStock(userId, stockId);
        }
        Set<Long> existing = new HashSet<>();
        for (StockGroupMember member : memberMapper.ofGroup(userId, groupId)) {
            existing.add(member.getStockId());
        }
        for (Long stockId : wanted) {
            if (existing.add(stockId)) {
                memberMapper.insertOne(stockId, groupId);
            }
        }
        return toView(loadOwnedGroup(userId, groupId), groupCounts(userId).getOrDefault(groupId, 0));
    }

    @Transactional
    public void removeMember(Long userId, Long groupId, Long stockId) {
        loadOwnedGroup(userId, groupId);
        loadOwnedStock(userId, stockId);
        memberMapper.deleteOne(stockId, groupId);
    }

    /** Drops every group membership and tag of a stock that is being removed. */
    @Transactional
    public void detachStock(Long stockId) {
        memberMapper.deleteByStock(stockId);
        assignmentMapper.deleteByStock(stockId);
    }

    /**
     * Ownership gate for the enhanced watchlist filter (F-06): a group id from another user
     * answers 404 instead of silently returning an empty list.
     */
    public void assertGroupOwned(Long userId, Long groupId) {
        loadOwnedGroup(userId, groupId);
    }

    public void assertTagOwned(Long userId, Long tagId) {
        loadOwnedTag(userId, tagId);
    }

    /**
     * Legacy compatibility for {@code StockUpsertRequest.groupName}: ensures the group exists
     * and makes it the stock's only group, so an old client keeps working after V7.
     */
    @Transactional
    public void assignToGroupName(Long userId, Long stockId, String groupName) {
        String name = requireName(groupName, MAX_GROUP_NAME, "分组名称");
        StockGroup group = findGroupByName(userId, name);
        if (group == null) {
            group = new StockGroup();
            group.setUserId(userId);
            group.setName(name);
            group.setSortOrder(0);
            try {
                groupMapper.insert(group);
            } catch (DuplicateKeyException ex) {
                group = findGroupByName(userId, name);
            }
        }
        if (group == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "分组创建失败，请重试");
        }
        memberMapper.deleteByStock(stockId);
        memberMapper.insertOne(stockId, group.getId());
    }

    // -------------------------------------------------------------------- tags

    public List<TagView> listTags(Long userId) {
        List<StockTag> tags = tagMapper.selectList(new LambdaQueryWrapper<StockTag>()
                .eq(StockTag::getUserId, userId)
                .orderByAsc(StockTag::getSortOrder)
                .orderByAsc(StockTag::getId));
        Map<Long, Integer> counts = tagCounts(userId);
        return tags.stream()
                .map(tag -> toView(tag, counts.getOrDefault(tag.getId(), 0)))
                .toList();
    }

    @Transactional
    public TagView createTag(Long userId, TagRequest request) {
        String name = requireName(request == null ? null : request.name(), MAX_TAG_NAME, "标签名称");
        String color = normalizeColor(request.color());
        ensureTagNameFree(userId, name, null);

        StockTag tag = new StockTag();
        tag.setUserId(userId);
        tag.setName(name);
        tag.setColor(color);
        tag.setSortOrder(request.sortOrder() == null ? 0 : request.sortOrder());
        try {
            tagMapper.insert(tag);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "标签名称已存在");
        }
        return toView(tag, 0);
    }

    @Transactional
    public TagView updateTag(Long userId, Long tagId, TagRequest request) {
        StockTag tag = loadOwnedTag(userId, tagId);
        if (request != null && request.name() != null && !request.name().isBlank()) {
            String name = requireName(request.name(), MAX_TAG_NAME, "标签名称");
            ensureTagNameFree(userId, name, tagId);
            tag.setName(name);
        }
        if (request != null && request.color() != null) {
            tag.setColor(normalizeColor(request.color()));
        }
        if (request != null && request.sortOrder() != null) {
            tag.setSortOrder(request.sortOrder());
        }
        try {
            tagMapper.updateById(tag);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "标签名称已存在");
        }
        return toView(tag, tagCounts(userId).getOrDefault(tagId, 0));
    }

    @Transactional
    public void deleteTag(Long userId, Long tagId) {
        loadOwnedTag(userId, tagId);
        assignmentMapper.deleteByTag(tagId);
        tagMapper.deleteById(tagId);
    }

    /** Replaces the stock's tag set: the request is the complete desired state. */
    @Transactional
    public List<TagView> setStockTags(Long userId, Long stockId, List<Long> tagIds) {
        loadOwnedStock(userId, stockId);
        List<Long> wanted = distinctIds(tagIds);
        if (!wanted.isEmpty()) {
            List<StockTag> owned = tagMapper.selectList(new LambdaQueryWrapper<StockTag>()
                    .eq(StockTag::getUserId, userId)
                    .in(StockTag::getId, wanted));
            if (owned.size() != wanted.size()) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "标签不存在");
            }
        }
        assignmentMapper.deleteByStock(stockId);
        for (Long tagId : wanted) {
            assignmentMapper.insertOne(stockId, tagId);
        }
        return tagsOfStock(userId, stockId);
    }

    public List<TagView> tagsOfStock(Long userId, Long stockId) {
        Map<Long, StockTag> owned = tagsById(userId);
        List<TagView> views = new ArrayList<>();
        for (StockTagAssignment assignment : assignmentMapper.ofStock(userId, stockId)) {
            StockTag tag = owned.get(assignment.getTagId());
            if (tag != null) {
                views.add(toView(tag, 0));
            }
        }
        views.sort(this::compareTag);
        return views;
    }

    // ------------------------------------------------------- read side for lists

    /** Groups and tags for every stock of the caller, in one pass (watchlist listing). */
    public Map<Long, StockTaxonomy> taxonomyByStock(Long userId) {
        Map<Long, StockGroup> groups = groupsById(userId);
        Map<Long, StockTag> tags = tagsById(userId);

        Map<Long, List<GroupView>> groupsByStock = new HashMap<>();
        for (StockGroupMember member : memberMapper.ofUser(userId)) {
            StockGroup group = groups.get(member.getGroupId());
            if (group != null) {
                groupsByStock.computeIfAbsent(member.getStockId(), key -> new ArrayList<>())
                        .add(toView(group, 0));
            }
        }
        Map<Long, List<TagView>> tagsByStock = new HashMap<>();
        for (StockTagAssignment assignment : assignmentMapper.ofUser(userId)) {
            StockTag tag = tags.get(assignment.getTagId());
            if (tag != null) {
                tagsByStock.computeIfAbsent(assignment.getStockId(), key -> new ArrayList<>())
                        .add(toView(tag, 0));
            }
        }

        Set<Long> stockIds = new LinkedHashSet<>(groupsByStock.keySet());
        stockIds.addAll(tagsByStock.keySet());
        Map<Long, StockTaxonomy> taxonomy = new LinkedHashMap<>();
        for (Long stockId : stockIds) {
            List<GroupView> stockGroups = new ArrayList<>(groupsByStock.getOrDefault(stockId, List.of()));
            List<TagView> stockTags = new ArrayList<>(tagsByStock.getOrDefault(stockId, List.of()));
            stockGroups.sort(this::compareGroup);
            stockTags.sort(this::compareTag);
            taxonomy.put(stockId, new StockTaxonomy(stockGroups, stockTags));
        }
        return taxonomy;
    }

    public StockTaxonomy taxonomyOf(Long userId, Long stockId) {
        Map<Long, StockGroup> groups = groupsById(userId);
        Map<Long, StockTag> tags = tagsById(userId);

        List<GroupView> stockGroups = new ArrayList<>();
        for (StockGroupMember member : memberMapper.ofStock(userId, stockId)) {
            StockGroup group = groups.get(member.getGroupId());
            if (group != null) {
                stockGroups.add(toView(group, 0));
            }
        }
        List<TagView> stockTags = new ArrayList<>();
        for (StockTagAssignment assignment : assignmentMapper.ofStock(userId, stockId)) {
            StockTag tag = tags.get(assignment.getTagId());
            if (tag != null) {
                stockTags.add(toView(tag, 0));
            }
        }
        stockGroups.sort(this::compareGroup);
        stockTags.sort(this::compareTag);
        return new StockTaxonomy(stockGroups, stockTags);
    }

    // ------------------------------------------------------------------ helpers

    private Map<Long, Integer> groupCounts(Long userId) {
        Map<Long, Integer> counts = new HashMap<>();
        for (StockGroupMember member : memberMapper.ofUser(userId)) {
            counts.merge(member.getGroupId(), 1, Integer::sum);
        }
        return counts;
    }

    private Map<Long, Integer> tagCounts(Long userId) {
        Map<Long, Integer> counts = new HashMap<>();
        for (StockTagAssignment assignment : assignmentMapper.ofUser(userId)) {
            counts.merge(assignment.getTagId(), 1, Integer::sum);
        }
        return counts;
    }

    private Map<Long, StockGroup> groupsById(Long userId) {
        Map<Long, StockGroup> groups = new LinkedHashMap<>();
        for (StockGroup group : groupMapper.selectList(new LambdaQueryWrapper<StockGroup>()
                .eq(StockGroup::getUserId, userId)
                .orderByAsc(StockGroup::getSortOrder)
                .orderByAsc(StockGroup::getId))) {
            groups.put(group.getId(), group);
        }
        return groups;
    }

    private Map<Long, StockTag> tagsById(Long userId) {
        Map<Long, StockTag> tags = new LinkedHashMap<>();
        for (StockTag tag : tagMapper.selectList(new LambdaQueryWrapper<StockTag>()
                .eq(StockTag::getUserId, userId)
                .orderByAsc(StockTag::getSortOrder)
                .orderByAsc(StockTag::getId))) {
            tags.put(tag.getId(), tag);
        }
        return tags;
    }

    private StockGroup findGroupByName(Long userId, String name) {
        List<StockGroup> rows = groupMapper.selectList(new LambdaQueryWrapper<StockGroup>()
                .eq(StockGroup::getUserId, userId)
                .eq(StockGroup::getName, name)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private StockGroup loadOwnedGroup(Long userId, Long groupId) {
        StockGroup group = groupMapper.selectById(groupId);
        if (group == null || !userId.equals(group.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "分组不存在");
        }
        return group;
    }

    private StockTag loadOwnedTag(Long userId, Long tagId) {
        StockTag tag = tagMapper.selectById(tagId);
        if (tag == null || !userId.equals(tag.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "标签不存在");
        }
        return tag;
    }

    private Stock loadOwnedStock(Long userId, Long stockId) {
        Stock stock = stockMapper.selectById(stockId);
        if (stock == null || !userId.equals(stock.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "自选股不存在");
        }
        return stock;
    }

    private void ensureGroupNameFree(Long userId, String name, Long excludeId) {
        LambdaQueryWrapper<StockGroup> wrapper = new LambdaQueryWrapper<StockGroup>()
                .eq(StockGroup::getUserId, userId)
                .eq(StockGroup::getName, name);
        if (excludeId != null) {
            wrapper.ne(StockGroup::getId, excludeId);
        }
        Long count = groupMapper.selectCount(wrapper);
        if (count != null && count > 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "分组名称已存在");
        }
    }

    private void ensureTagNameFree(Long userId, String name, Long excludeId) {
        LambdaQueryWrapper<StockTag> wrapper = new LambdaQueryWrapper<StockTag>()
                .eq(StockTag::getUserId, userId)
                .eq(StockTag::getName, name);
        if (excludeId != null) {
            wrapper.ne(StockTag::getId, excludeId);
        }
        Long count = tagMapper.selectCount(wrapper);
        if (count != null && count > 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "标签名称已存在");
        }
    }

    private String requireName(String raw, int maxLength, String label) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, label + "不能为空");
        }
        String name = raw.trim();
        if (name.length() > maxLength) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, label + "不能超过 " + maxLength + " 个字符");
        }
        return name;
    }

    private String normalizeColor(String color) {
        if (color == null) {
            return null;
        }
        String value = color.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.length() > MAX_COLOR) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "颜色值不能超过 " + MAX_COLOR + " 个字符");
        }
        return value;
    }

    private List<Long> distinctIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null) {
                unique.add(id);
            }
        }
        if (unique.size() > MAX_MEMBERS_PER_CALL) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "单次最多操作 " + MAX_MEMBERS_PER_CALL + " 个标的");
        }
        return List.copyOf(unique);
    }

    private GroupView toView(StockGroup group, int memberCount) {
        return new GroupView(group.getId(), group.getName(),
                group.getSortOrder() == null ? 0 : group.getSortOrder(), memberCount, group.getCreatedAt());
    }

    private TagView toView(StockTag tag, int usageCount) {
        return new TagView(tag.getId(), tag.getName(), tag.getColor(),
                tag.getSortOrder() == null ? 0 : tag.getSortOrder(), usageCount, tag.getCreatedAt());
    }

    private int compareGroup(GroupView left, GroupView right) {
        int byOrder = Integer.compare(left.sortOrder(), right.sortOrder());
        return byOrder != 0 ? byOrder : Long.compare(left.id(), right.id());
    }

    private int compareTag(TagView left, TagView right) {
        int byOrder = Integer.compare(left.sortOrder(), right.sortOrder());
        return byOrder != 0 ? byOrder : Long.compare(left.id(), right.id());
    }
}
