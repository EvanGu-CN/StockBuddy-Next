package com.stockbuddy.core.service;

import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.PolicyFactory;
import org.springframework.stereotype.Service;

/**
 * OWASP HTML sanitizer: model output must be cleaned before storage / rendering.
 */
@Service
public class HtmlSanitizerService {

    private final PolicyFactory policy = new HtmlPolicyBuilder()
            .allowElements("p", "br", "strong", "b", "em", "i", "ul", "ol", "li",
                    "h1", "h2", "h3", "h4", "blockquote", "code", "pre",
                    "table", "thead", "tbody", "tr", "td", "th", "a", "span")
            // 只保留 http/https 链接；javascript: 等伪协议会被丢弃
            .allowUrlProtocols("http", "https")
            .allowAttributes("href").onElements("a")
            .requireRelNofollowOnLinks()
            .toFactory();

    public String sanitize(String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        return policy.sanitize(html);
    }
}
