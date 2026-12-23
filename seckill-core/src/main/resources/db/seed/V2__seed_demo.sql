-- Development/demo seed data. Only loaded when SPRING_FLYWAY_LOCATIONS includes classpath:db/seed.
-- Demo users user1..user5 all use password "123456" (BCrypt). Never load this in production.

INSERT INTO t_user (username, password, nickname, role, status) VALUES
('user1', '$2a$10$d1gRAtHRbh2eP2PZVFF8ZO.orrWbcJgDDAZv8kceth20MiqaOGHja', '演示用户1', 'USER', 1),
('user2', '$2a$10$d1gRAtHRbh2eP2PZVFF8ZO.orrWbcJgDDAZv8kceth20MiqaOGHja', '演示用户2', 'USER', 1),
('user3', '$2a$10$d1gRAtHRbh2eP2PZVFF8ZO.orrWbcJgDDAZv8kceth20MiqaOGHja', '演示用户3', 'USER', 1),
('user4', '$2a$10$d1gRAtHRbh2eP2PZVFF8ZO.orrWbcJgDDAZv8kceth20MiqaOGHja', '演示用户4', 'USER', 1),
('user5', '$2a$10$d1gRAtHRbh2eP2PZVFF8ZO.orrWbcJgDDAZv8kceth20MiqaOGHja', '演示用户5', 'USER', 1);

INSERT INTO t_goods (goods_name, goods_title, goods_img, goods_price, goods_detail) VALUES
('iPhone 17 Pro', '旗舰新品，限时秒杀', 'https://cdn.example.com/goods/iphone17pro.jpg', 7999.00, '演示商品：iPhone 17 Pro 256GB'),
('MacBook Air M4', '轻薄本，限时秒杀', 'https://cdn.example.com/goods/macbook-air-m4.jpg', 7499.00, '演示商品：MacBook Air M4 16GB/512GB'),
('AirPods Pro 3', '降噪耳机，限时秒杀', 'https://cdn.example.com/goods/airpods-pro-3.jpg', 1899.00, '演示商品：AirPods Pro 3'),
('Apple Watch Ultra 3', '运动手表，限时秒杀', 'https://cdn.example.com/goods/watch-ultra-3.jpg', 5999.00, '演示商品：Apple Watch Ultra 3'),
('iPad Pro 13', '生产力平板，限时秒杀', 'https://cdn.example.com/goods/ipad-pro-13.jpg', 8999.00, '演示商品：iPad Pro 13 256GB');

-- Activity 1: currently within its time window, still DRAFT (preheat it via admin API).
-- Activity 2: upcoming, DRAFT. Activity 3: already ended.
INSERT INTO t_seckill_activity (goods_id, seckill_price, stock_count, start_time, end_time, status, version) VALUES
(1, 4999.00, 100, DATE_SUB(NOW(), INTERVAL 1 HOUR), DATE_ADD(NOW(), INTERVAL 2 HOUR), 0, 0),
(2, 5999.00, 50, DATE_ADD(NOW(), INTERVAL 1 DAY), DATE_ADD(NOW(), INTERVAL 26 HOUR), 0, 0),
(3, 1299.00, 30, DATE_SUB(NOW(), INTERVAL 2 DAY), DATE_SUB(NOW(), INTERVAL 1 DAY), 2, 0);
