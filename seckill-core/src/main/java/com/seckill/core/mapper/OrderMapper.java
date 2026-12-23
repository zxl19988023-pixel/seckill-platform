package com.seckill.core.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.seckill.core.entity.SeckillOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface OrderMapper extends BaseMapper<SeckillOrder> {

    String COLUMNS = "id, user_id, activity_id, order_no, amount, status, create_time, update_time, pay_time";

    @Select("SELECT " + COLUMNS + " FROM t_seckill_order WHERE user_id = #{userId} AND activity_id = #{activityId} LIMIT 1")
    SeckillOrder selectByUserAndActivity(@Param("userId") Long userId, @Param("activityId") Long activityId);

    @Update("UPDATE t_seckill_order SET status = 1, pay_time = NOW(), update_time = NOW() " +
            "WHERE id = #{orderId} AND user_id = #{userId} AND status = 0")
    int markPaid(@Param("orderId") Long orderId, @Param("userId") Long userId);

    @Update("UPDATE t_seckill_order SET status = 2, update_time = NOW() " +
            "WHERE id = #{orderId} AND user_id = #{userId} AND status = 0")
    int markCanceledByUser(@Param("orderId") Long orderId, @Param("userId") Long userId);

    @Update("UPDATE t_seckill_order SET status = 2, update_time = NOW() " +
            "WHERE id = #{orderId} AND status = 0")
    int markCanceledBySystem(@Param("orderId") Long orderId);

    @Select("SELECT " + COLUMNS + " FROM t_seckill_order WHERE status = 0 AND create_time < #{deadline} " +
            "ORDER BY id LIMIT #{limit}")
    List<SeckillOrder> selectExpiredUnpaid(@Param("deadline") LocalDateTime deadline, @Param("limit") int limit);

    @Select("SELECT " + COLUMNS + " FROM t_seckill_order WHERE status = 2 AND update_time >= #{since} " +
            "ORDER BY update_time DESC LIMIT #{limit}")
    List<SeckillOrder> selectRecentlyCanceled(@Param("since") LocalDateTime since, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM t_seckill_order WHERE activity_id = #{activityId} AND status = #{status}")
    long countByActivityAndStatus(@Param("activityId") Long activityId, @Param("status") Integer status);

    @Select("SELECT COUNT(*) FROM t_seckill_order WHERE activity_id = #{activityId} AND status IN (0, 1)")
    long countActiveByActivity(@Param("activityId") Long activityId);
}
