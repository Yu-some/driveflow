package com.driveflow.modules.statistics;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.statistics.StatisticsService.Stats;
import com.driveflow.modules.statistics.StatisticsService.StoreBoard;
import com.driveflow.modules.user.entity.Account.UserView;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

@RestController
@RequestMapping("/api/v1")
public class StatisticsController {
    private final StatisticsService statistics;

    public StatisticsController(StatisticsService statistics) {
        this.statistics = statistics;
    }

    @GetMapping("/admin/statistics")
    public ApiResponse<Stats> stats(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
                                    @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        return ApiResponse.ok(statistics.stats(startDate, endDate));
    }

    // 门店管理员只看本店台账，总部看全部门店；合计行等于各分店相加，可与线下台账逐笔核对。
    @GetMapping("/admin/statistics/stores")
    public ApiResponse<StoreBoard> stores(@AuthenticationPrincipal UserView actor,
                                          @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
                                          @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        return ApiResponse.ok(statistics.storeBoard(startDate, endDate, actor.storeId()));
    }
}
