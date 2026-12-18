package com.stockbuddy.core.quote;

import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class QuoteSnapshotTest {

    @Test
    void normalisesNumbersToPlainDecimalStrings() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("market", "A_SHARE");
        payload.put("secid", "1.601318");
        payload.put("last", 55.03d);
        payload.put("marketCap", "1.05E+12");
        payload.put("pb", "1.0500");

        QuoteSnapshot snapshot = QuoteSnapshot.fromUpstream(payload);

        assertThat(snapshot.last()).isEqualTo("55.03");
        assertThat(snapshot.marketCap()).isEqualTo("1050000000000");
        assertThat(snapshot.pb()).isEqualTo("1.0500");
    }

    @Test
    void unparsableValuesBecomeNullInsteadOfZero() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("market", "HK_STOCK");
        payload.put("secid", "116.00700");
        payload.put("last", "-");
        payload.put("pe", "N/A");
        payload.put("dividendYield", null);

        QuoteSnapshot snapshot = QuoteSnapshot.fromUpstream(payload);

        assertThat(snapshot.last()).isNull();
        assertThat(snapshot.pe()).isNull();
        assertThat(snapshot.dividendYield()).isNull();
        assertThat(snapshot.priced()).isFalse();
    }

    @Test
    void asStaleKeepsTheOriginalValues() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("market", "A_SHARE");
        payload.put("secid", "1.601318");
        payload.put("last", "55.03");
        payload.put("source", "TENCENT");

        QuoteSnapshot stale = QuoteSnapshot.fromUpstream(payload).asStale();

        assertThat(stale.stale()).isTrue();
        assertThat(stale.last()).isEqualTo("55.03");
        assertThat(stale.source()).isEqualTo("TENCENT");
    }
}
