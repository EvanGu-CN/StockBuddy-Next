package com.stockbuddy.core.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

/**
 * Routes shared result-topic messages to the valuation or research processor by batchType.
 */
@Service
public class TaskEventRouter {

    private final ValuationEventProcessor valuationProcessor;
    private final ResearchEventProcessor researchProcessor;
    private final ObjectMapper objectMapper;

    public TaskEventRouter(ValuationEventProcessor valuationProcessor,
                           ResearchEventProcessor researchProcessor,
                           ObjectMapper objectMapper) {
        this.valuationProcessor = valuationProcessor;
        this.researchProcessor = researchProcessor;
        this.objectMapper = objectMapper;
    }

    public void route(String payloadJson) {
        JsonNode root;
        try {
            root = objectMapper.readTree(payloadJson);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("invalid task event json", ex);
        }
        if ("RESEARCH".equalsIgnoreCase(root.path("batchType").asText())) {
            researchProcessor.process(payloadJson);
        } else {
            valuationProcessor.process(payloadJson);
        }
    }
}
