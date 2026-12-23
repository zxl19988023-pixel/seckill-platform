package com.seckill.core.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.seckill.core.entity.Goods;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GoodsMapper extends BaseMapper<Goods> {
}
