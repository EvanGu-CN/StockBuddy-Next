package com.stockbuddy.core.research.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.research.domain.ArchiveRequest;
import com.stockbuddy.core.research.domain.ConversationDetail;
import com.stockbuddy.core.research.domain.ConversationView;
import com.stockbuddy.core.research.domain.CreateConversationRequest;
import com.stockbuddy.core.research.domain.ResearchReportDetail;
import com.stockbuddy.core.research.domain.SendMessageRequest;
import com.stockbuddy.core.research.service.AskDypService;
import com.stockbuddy.core.security.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ask-DYP conversations (J-07).
 *
 * <p>{@code POST /{id}/messages} is the synchronous streaming channel: the round is charged
 * before the stream opens, Python's {@code delta/citation} frames are forwarded verbatim and
 * the browser receives a terminal {@code done} or {@code error} frame. Everything else in the
 * AI stack stays on Kafka — this is the deliberate architectural contrast.
 */
@RestController
@RequestMapping("/api/v2/research/conversations")
public class AskDypController {

    private final AskDypService askDypService;

    public AskDypController(AskDypService askDypService) {
        this.askDypService = askDypService;
    }

    @GetMapping
    public ApiResponse<List<ConversationView>> list() {
        return ApiResponse.ok(askDypService.list(UserContext.requireUserId()));
    }

    @PostMapping
    public ApiResponse<ConversationView> create(@Valid @RequestBody CreateConversationRequest request) {
        return ApiResponse.ok(askDypService.create(UserContext.requireUserId(), request));
    }

    @GetMapping("/{id}")
    public ApiResponse<ConversationDetail> detail(@PathVariable Long id) {
        return ApiResponse.ok(askDypService.detail(UserContext.requireUserId(), id));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        askDypService.delete(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    @PostMapping(value = "/{id}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter send(@PathVariable Long id,
                           @Valid @RequestBody SendMessageRequest request,
                           HttpServletResponse response) {
        Long userId = UserContext.requireUserId();
        // charge + persist the question before the stream opens: an HTTP error (401/402/404)
        // must be a normal JSON response, never a half-open event stream
        AskDypService.Round round = askDypService.startRound(userId, id, request.question(),
                request.aiSource());
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean clientGone = new AtomicBoolean(false);

        Thread.startVirtualThread(() -> {
            try {
                askDypService.streamRound(round, (event, data) -> {
                    if (clientGone.get()) {
                        return;
                    }
                    try {
                        emitter.send(SseEmitter.event().name(event).data(data, MediaType.TEXT_PLAIN));
                    } catch (IOException | IllegalStateException ex) {
                        // browser closed the tab: keep persisting, stop forwarding
                        clientGone.set(true);
                    }
                });
                if (!clientGone.get()) {
                    emitter.complete();
                }
            } catch (RuntimeException ex) {
                if (!clientGone.get()) {
                    emitter.completeWithError(ex);
                }
            }
        });
        return emitter;
    }

    @PostMapping("/{id}/archive")
    public ApiResponse<ResearchReportDetail> archive(@PathVariable Long id,
                                                     @RequestBody(required = false) ArchiveRequest request) {
        Long messageId = request == null ? null : request.messageId();
        return ApiResponse.ok(askDypService.archive(UserContext.requireUserId(), id, messageId));
    }
}
