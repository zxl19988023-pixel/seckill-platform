package com.seckill.api.controller;

import com.seckill.common.api.Result;
import com.seckill.core.dto.GoodsVO;
import com.seckill.core.service.GoodsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/goods")
@RequiredArgsConstructor
public class GoodsController {

    private final GoodsService goodsService;

    @GetMapping("/list")
    public Result<List<GoodsVO>> list() {
        return Result.success(goodsService.listGoods());
    }

    @GetMapping("/{id}")
    public Result<GoodsVO> detail(@PathVariable long id) {
        return Result.success(goodsService.getGoods(id));
    }
}
