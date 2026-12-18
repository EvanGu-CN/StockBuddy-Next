package com.stockbuddy.core.controller.dto;

import java.util.List;

public record ResearchRunDetail(BatchView batch, List<ResearchReportView> reports) {
}
