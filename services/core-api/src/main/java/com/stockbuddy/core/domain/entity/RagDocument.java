package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * RAG document metadata. Chunks and vectors are written by the Python ai-engine.
 */
@Data
@TableName("rag_documents")
public class RagDocument {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String docUid;

    private Long userId;

    private String market;

    private String secid;

    private String stockName;

    private String fiscalPeriod;

    private String sourceType;

    private String title;

    private String sourceUrl;

    private String fileName;

    private String fileHash;

    private Integer pageCount;

    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
