package com.seckill.core.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.seckill.common.api.ErrorCode;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.dto.GoodsVO;
import com.seckill.core.entity.Goods;
import com.seckill.core.mapper.GoodsMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class GoodsService {

    private final GoodsMapper goodsMapper;
    private final Cache<String, List<GoodsVO>> listCache = Caffeine.newBuilder()
            .maximumSize(1)
            .expireAfterWrite(Duration.ofSeconds(5))
            .build();

    public GoodsService(GoodsMapper goodsMapper) {
        this.goodsMapper = goodsMapper;
    }

    public List<GoodsVO> listGoods() {
        return listCache.get("all", key -> goodsMapper.selectList(null).stream()
                .map(GoodsService::toVO)
                .collect(Collectors.toUnmodifiableList()));
    }

    public GoodsVO getGoods(long id) {
        Goods goods = goodsMapper.selectById(id);
        if (goods == null) {
            throw new SeckillException(ErrorCode.GOODS_NOT_FOUND);
        }
        return toVO(goods);
    }

    public GoodsVO createGoods(String name, String title, String img, BigDecimal price, String detail) {
        if (name == null || name.isBlank() || price == null || price.signum() <= 0) {
            throw new SeckillException(ErrorCode.BAD_REQUEST, "商品名称和价格必须合法");
        }
        Goods goods = new Goods();
        goods.setGoodsName(name.trim());
        goods.setGoodsTitle(title);
        goods.setGoodsImg(img);
        goods.setGoodsPrice(price);
        goods.setGoodsDetail(detail);
        goodsMapper.insert(goods);
        listCache.invalidateAll();
        return getGoods(goods.getId());
    }

    private static GoodsVO toVO(Goods goods) {
        return new GoodsVO(
                goods.getId(),
                goods.getGoodsName(),
                goods.getGoodsTitle(),
                goods.getGoodsImg(),
                goods.getGoodsPrice(),
                goods.getGoodsDetail(),
                goods.getCreateTime());
    }
}
