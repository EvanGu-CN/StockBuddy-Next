package com.stockbuddy.core.controller.dto;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * O-06：一次安全演练的只读结果。
 *
 * <p>演练使用固定样本，不读取用户私有数据，也不返回任何密钥明文或密文全文。
 */
public record SecurityDrillView(
        String drill,
        String title,
        boolean passed,
        String summary,
        List<Check> checks,
        Map<String, Object> evidence,
        long durationMs,
        LocalDateTime checkedAt
) {

    public record Check(String name, boolean passed, String detail) {
    }
}
