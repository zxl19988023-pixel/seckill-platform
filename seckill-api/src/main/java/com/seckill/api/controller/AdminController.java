package com.seckill.api.controller;

import com.seckill.api.dto.CreateActivityRequest;
import com.seckill.api.dto.CreateGoodsRequest;
import com.seckill.common.api.Result;
import com.seckill.core.dto.ActivityStatsVO;
import com.seckill.core.dto.ActivityVO;
import com.seckill.core.dto.GoodsVO;
import com.seckill.core.service.ActivityService;
import com.seckill.core.service.GoodsService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin operations, protected by Spring Security role ADMIN (see SecurityConfig).
 */
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminController {

    private final GoodsService goodsService;
    private final ActivityService activityService;

    @PostMapping("/goods")
    public Result<GoodsVO> createGoods(@Valid @RequestBody CreateGoodsRequest request) {
        return Result.success(goodsService.createGoods(
                request.goodsName(), request.goodsTitle(), request.goodsImg(),
                request.goodsPrice(), request.goodsDetail()));
    }

    @PostMapping("/activities")
    public Result<ActivityVO> createActivity(@Valid @RequestBody CreateActivityRequest request) {
        return Result.success(activityService.createActivity(
                request.goodsId(), request.seckillPrice(), request.stockCount(),
                request.startTime(), request.endTime()));
    }

    @PostMapping("/activities/{id}/preheat")
    public Result<ActivityVO> preheat(@PathVariable long id) {
        return Result.success(activityService.preheat(id));
    }

    @PostMapping("/activities/preheat-pending")
    public Result<Integer> preheatPending() {
        return Result.success(activityService.preheatAllPending());
    }

    @PostMapping("/activities/{id}/end")
    public Result<ActivityVO> end(@PathVariable long id) {
        return Result.success(activityService.endActivity(id));
    }

    @GetMapping("/activities/{id}/stats")
    public Result<ActivityStatsVO> stats(@PathVariable long id) {
        return Result.success(activityService.getStats(id));
    }
}
