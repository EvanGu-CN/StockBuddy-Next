package com.stockbuddy.core.research.domain;

import java.util.List;

public record ConversationDetail(
        ConversationView conversation,
        List<MessageView> messages
) {
}
