package com.stockbuddy.core.service;

import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory SSE hub keyed by batchId. Kafka event handlers (B-04) push realtime
 * progress here instead of clients polling.
 */
@Component
public class SseProgressBroker {

    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public SseEmitter register(String batchId) {
        return register(batchId, null);
    }

    public SseEmitter register(String batchId, Object initialStatusPayload) {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.computeIfAbsent(batchId, key -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> remove(batchId, emitter));
        emitter.onTimeout(() -> remove(batchId, emitter));
        emitter.onError(error -> remove(batchId, emitter));
        try {
            // Flush HTTP 200 headers immediately so browsers never log net::ERR_ABORTED on close.
            if (initialStatusPayload != null) {
                emitter.send(SseEmitter.event().name("batch-status")
                        .data(initialStatusPayload, MediaType.APPLICATION_JSON));
            } else {
                emitter.send(SseEmitter.event().comment("connected"));
            }
        } catch (IOException | IllegalStateException ex) {
            remove(batchId, emitter);
        }
        return emitter;
    }

    @Scheduled(fixedDelay = 20_000L)
    public void heartbeat() {
        for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : emitters.entrySet()) {
            String batchId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("ping"));
                } catch (IOException | IllegalStateException ex) {
                    remove(batchId, emitter);
                }
            }
        }
    }

    public void publish(String batchId, String eventName, Object payload) {
        List<SseEmitter> list = emitters.get(batchId);
        if (list == null) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(payload, MediaType.APPLICATION_JSON));
            } catch (IOException ex) {
                remove(batchId, emitter);
            }
        }
    }

    public void complete(String batchId) {
        List<SseEmitter> list = emitters.remove(batchId);
        if (list == null) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // client already disconnected
            }
        }
    }

    public int subscriberCount(String batchId) {
        List<SseEmitter> list = emitters.get(batchId);
        return list == null ? 0 : list.size();
    }

    private void remove(String batchId, SseEmitter emitter) {
        List<SseEmitter> list = emitters.get(batchId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(batchId);
            }
        }
    }
}
