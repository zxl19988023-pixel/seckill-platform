package com.seckill.api.controller;

import com.seckill.common.api.Result;
import com.seckill.core.dto.ActivityVO;
import com.seckill.core.service.ActivityService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/activity")
@RequiredArgsConstructor
public class ActivityController {

    private final ActivityService activityService;

    @GetMapping("/list")
    public Result<List<ActivityVO>> list() {
        return Result.success(activityService.listActivities());
    }

    @GetMapping("/{id}")
    public Result<ActivityVO> detail(@PathVariable long id) {
        return Result.success(activityService.getActivity(id));
    }
}
