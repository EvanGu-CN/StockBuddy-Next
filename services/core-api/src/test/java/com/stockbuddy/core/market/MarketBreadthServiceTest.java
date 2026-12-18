package com.stockbuddy.core.market;

import com.stockbuddy.core.market.client.MarketUpstreamGateway;
import com.stockbuddy.core.market.service.MarketBreadthService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MarketBreadthServiceTest {

    private final MarketBreadthService service = new MarketBreadthService();

    private static MarketUpstreamGateway.BreadthUpstream upstream(Integer total, Integer up, Integer down,
                                                                 Integer flat, Integer unknown,
                                                                 Integer limitUp, Integer limitDown,
                                                                 String error) {
        return new MarketUpstreamGateway.BreadthUpstream("EASTMONEY", "2026-12-05T10:00:00+08:00",
                "2026-12-04", total, up, down, flat, unknown, limitUp, limitDown,
                "PAGE_BINARY_SEARCH", error);
    }

    @Test
    void consistentCountsProduceARatio() {
        MarketBreadthService.Validated validated =
                service.validate(upstream(250, 130, 115, 5, 0, 37, 57, null));

        assertThat(validated.error()).isNull();
        assertThat(validated.view().up()).isEqualTo(130);
        assertThat(validated.view().upDownRatio()).isEqualByComparingTo("1.1304");
        assertThat(validated.view().tradeDate()).isEqualTo("2026-12-04");
    }

    @Test
    void countsThatDoNotAddUpAreRejected() {
        MarketBreadthService.Validated validated =
                service.validate(upstream(250, 130, 115, 5, 7, 37, 57, null));

        assertThat(validated.view()).isNull();
        assertThat(validated.error()).isEqualTo(MarketBreadthService.ERROR_INVALID_COUNTS);
    }

    @Test
    void negativeCountsAreRejected() {
        MarketBreadthService.Validated validated =
                service.validate(upstream(250, -1, 115, 5, 0, 37, 57, null));

        assertThat(validated.view()).isNull();
        assertThat(validated.error()).isEqualTo(MarketBreadthService.ERROR_INVALID_COUNTS);
    }

    @Test
    void aZeroDeclineCountYieldsNoRatio() {
        MarketBreadthService.Validated validated =
                service.validate(upstream(10, 10, 0, 0, 0, 3, 0, null));

        assertThat(validated.error()).isNull();
        assertThat(validated.view().upDownRatio()).isNull();
    }

    @Test
    void unprovableCountsStayNullWithAnExplicitNote() {
        MarketBreadthService.Validated validated =
                service.validate(upstream(250, 130, null, 5, null, 37, 57, "breadth_suspended_unverified"));

        assertThat(validated.error()).isNull();
        assertThat(validated.view().down()).isNull();
        assertThat(validated.view().unknown()).isNull();
        assertThat(validated.view().note()).contains("停牌");
    }

    @Test
    void aMissingUpstreamIsReportedNotGuessed() {
        MarketBreadthService.Validated validated = service.validate(null);

        assertThat(validated.view()).isNull();
        assertThat(validated.error()).isEqualTo("breadth_unavailable");
    }
}
