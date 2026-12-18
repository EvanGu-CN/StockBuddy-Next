package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.GroupMembersRequest;
import com.stockbuddy.core.controller.dto.GroupRequest;
import com.stockbuddy.core.controller.dto.GroupView;
import com.stockbuddy.core.controller.dto.StockTagsRequest;
import com.stockbuddy.core.controller.dto.TagRequest;
import com.stockbuddy.core.controller.dto.TagView;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.GroupTagService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Watchlist groups and tags (F-01).
 *
 * <p>Every method derives the owner from {@link UserContext}; ids belonging to another user
 * answer {@code 404} and a duplicate name answers {@code 409}. The routes are new-domain
 * additions and never touch the frozen {@code /api/v2/stocks} contract.
 */
@RestController
@RequestMapping("/api/v2")
public class GroupTagController {

    private final GroupTagService groupTagService;

    public GroupTagController(GroupTagService groupTagService) {
        this.groupTagService = groupTagService;
    }

    @GetMapping("/groups")
    public ApiResponse<List<GroupView>> groups() {
        return ApiResponse.ok(groupTagService.listGroups(UserContext.requireUserId()));
    }

    @PostMapping("/groups")
    public ApiResponse<GroupView> createGroup(@RequestBody(required = false) GroupRequest request) {
        return ApiResponse.ok(groupTagService.createGroup(UserContext.requireUserId(), request));
    }

    @PutMapping("/groups/{id}")
    public ApiResponse<GroupView> updateGroup(@PathVariable Long id,
                                              @RequestBody(required = false) GroupRequest request) {
        return ApiResponse.ok(groupTagService.updateGroup(UserContext.requireUserId(), id, request));
    }

    @DeleteMapping("/groups/{id}")
    public ApiResponse<Void> deleteGroup(@PathVariable Long id) {
        groupTagService.deleteGroup(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    @PostMapping("/groups/{id}/members")
    public ApiResponse<GroupView> addMembers(@PathVariable Long id,
                                             @RequestBody(required = false) GroupMembersRequest request) {
        List<Long> stockIds = request == null ? List.of() : request.stockIds();
        return ApiResponse.ok(groupTagService.addMembers(UserContext.requireUserId(), id, stockIds));
    }

    @DeleteMapping("/groups/{id}/members/{stockId}")
    public ApiResponse<Void> removeMember(@PathVariable Long id, @PathVariable Long stockId) {
        groupTagService.removeMember(UserContext.requireUserId(), id, stockId);
        return ApiResponse.ok();
    }

    @GetMapping("/tags")
    public ApiResponse<List<TagView>> tags() {
        return ApiResponse.ok(groupTagService.listTags(UserContext.requireUserId()));
    }

    @PostMapping("/tags")
    public ApiResponse<TagView> createTag(@RequestBody(required = false) TagRequest request) {
        return ApiResponse.ok(groupTagService.createTag(UserContext.requireUserId(), request));
    }

    @PutMapping("/tags/{id}")
    public ApiResponse<TagView> updateTag(@PathVariable Long id,
                                          @RequestBody(required = false) TagRequest request) {
        return ApiResponse.ok(groupTagService.updateTag(UserContext.requireUserId(), id, request));
    }

    @DeleteMapping("/tags/{id}")
    public ApiResponse<Void> deleteTag(@PathVariable Long id) {
        groupTagService.deleteTag(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    /** Replaces the stock's tag set (empty list clears it). */
    @PostMapping("/stocks/{id}/tags")
    public ApiResponse<List<TagView>> setStockTags(@PathVariable Long id,
                                                   @RequestBody(required = false) StockTagsRequest request) {
        List<Long> tagIds = request == null ? List.of() : request.tagIds();
        return ApiResponse.ok(groupTagService.setStockTags(UserContext.requireUserId(), id, tagIds));
    }
}
