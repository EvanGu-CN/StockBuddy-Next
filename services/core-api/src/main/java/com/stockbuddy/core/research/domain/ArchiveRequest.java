package com.stockbuddy.core.research.domain;

/**
 * Archives one answer into the research library. A null {@code messageId} archives the
 * latest assistant message of the conversation.
 */
public record ArchiveRequest(Long messageId) {
}
