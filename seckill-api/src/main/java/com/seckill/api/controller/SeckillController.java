package com.seckill.api.controller;

import com.seckill.api.dto.SeckillExecuteRequest;
import com.seckill.api.dto.SeckillExecuteVO;
import com.seckill.api.dto.SeckillExecution;
import com.seckill.api.dto.SeckillPathVO;
import com.seckill.api.security.SecurityUtils;
import com.seckill.api.service.SeckillAppService;
import com.seckill.common.api.Result;
import com.seckill.core.dto.SeckillResultVO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/seckill")
@RequiredArgsConstructor
public class SeckillController {

    private final SeckillAppService seckillAppService;

    @GetMapping("/path/{activityId}")
    public Result<SeckillPathVO> path(@PathVariable long activityId) {
        long userId = SecurityUtils.currentUser().userId();
        return Result.success(seckillAppService.getPath(userId, activityId));
    }

    /**
     * Hot path. Business outcomes carry their own HTTP status and JSON code without throwing.
     */
    @PostMapping("/{path}/execute")
    public ResponseEntity<Result<SeckillExecuteVO>> execute(@PathVariable String path,
                                                            @Valid @RequestBody SeckillExecuteRequest request) {
        long userId = SecurityUtils.currentUser().userId();
        SeckillExecution execution = seckillAppService.execute(userId, request.activityId(), path);
        if (execution.successful()) {
            SeckillExecuteVO data = new SeckillExecuteVO(execution.eventId(), "QUEUING", request.activityId());
            return ResponseEntity.ok(Result.success(data));
        }
        return ResponseEntity.status(execution.errorCode().httpStatus())
                .body(Result.error(execution.errorCode(), execution.message()));
    }

    @GetMapping("/result/{activityId}")
    public Result<SeckillResultVO> result(@PathVariable long activityId) {
        long userId = SecurityUtils.currentUser().userId();
        return Result.success(seckillAppService.getResult(userId, activityId));
    }
}
