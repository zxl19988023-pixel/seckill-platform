package com.seckill.api.controller;

import com.seckill.api.security.LoginUser;
import com.seckill.api.security.SecurityUtils;
import com.seckill.common.api.Result;
import com.seckill.core.dto.OrderVO;
import com.seckill.core.service.OrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/order")
@RequiredArgsConstructor
public class OrderController {

    private final OrderService orderService;

    @GetMapping("/{orderId}")
    public Result<OrderVO> detail(@PathVariable long orderId) {
        LoginUser current = SecurityUtils.currentUser();
        return Result.success(orderService.getOrderForUser(orderId, current.userId(), current.isAdmin()));
    }

    @PostMapping("/pay/{orderId}")
    public Result<OrderVO> pay(@PathVariable long orderId) {
        long userId = SecurityUtils.currentUser().userId();
        return Result.success(orderService.payOrder(orderId, userId));
    }

    @PostMapping("/cancel/{orderId}")
    public Result<OrderVO> cancel(@PathVariable long orderId) {
        long userId = SecurityUtils.currentUser().userId();
        return Result.success(orderService.cancelOrder(orderId, userId));
    }
}
