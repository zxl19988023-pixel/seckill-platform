package com.seckill.core.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.seckill.core.entity.SeckillActivity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ActivityMapper extends BaseMapper<SeckillActivity> {

    @Update("UPDATE t_seckill_activity SET status = 1, version = version + 1, update_time = NOW() " +
            "WHERE id = #{id} AND status = 0")
    int markPreheated(@Param("id") Long id);

    @Update("UPDATE t_seckill_activity SET status = 0, version = version + 1, update_time = NOW() " +
            "WHERE id = #{id} AND status = 1")
    int revertPreheated(@Param("id") Long id);

    @Update("UPDATE t_seckill_activity SET status = 2, version = version + 1, update_time = NOW() " +
            "WHERE id = #{id} AND status <> 2")
    int markEnded(@Param("id") Long id);
}
