-- Production schema for the seckill platform (MySQL 8.0+).
-- Flyway applies this migration once in every environment; never edit an applied migration.

CREATE TABLE t_user (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    username    VARCHAR(64)  NOT NULL,
    password    VARCHAR(128) NOT NULL COMMENT 'BCrypt hash',
    nickname    VARCHAR(64)  DEFAULT NULL,
    role        VARCHAR(16)  NOT NULL DEFAULT 'USER' COMMENT 'USER or ADMIN',
    status      TINYINT      NOT NULL DEFAULT 1 COMMENT '1=enabled, 0=disabled',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_username (username)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'Platform users';

CREATE TABLE t_goods (
    id           BIGINT        NOT NULL AUTO_INCREMENT,
    goods_name   VARCHAR(128)  NOT NULL,
    goods_title  VARCHAR(256)  DEFAULT NULL,
    goods_img    VARCHAR(512)  DEFAULT NULL,
    goods_price  DECIMAL(10,2) NOT NULL,
    goods_detail TEXT          DEFAULT NULL,
    create_time  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    CONSTRAINT chk_goods_price CHECK (goods_price >= 0)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'Goods';

CREATE TABLE t_seckill_activity (
    id            BIGINT        NOT NULL AUTO_INCREMENT,
    goods_id      BIGINT        NOT NULL,
    seckill_price DECIMAL(10,2) NOT NULL,
    stock_count   INT           NOT NULL COMMENT 'Initial stock for this activity',
    start_time    DATETIME      NOT NULL,
    end_time      DATETIME      NOT NULL,
    status        TINYINT       NOT NULL DEFAULT 0 COMMENT '0=draft, 1=preheated, 2=ended',
    version       INT           NOT NULL DEFAULT 0 COMMENT 'Optimistic lock version',
    create_time   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_activity_goods (goods_id),
    KEY idx_activity_window (start_time, end_time),
    KEY idx_activity_status (status),
    CONSTRAINT chk_activity_price CHECK (seckill_price > 0),
    CONSTRAINT chk_activity_stock CHECK (stock_count > 0),
    CONSTRAINT chk_activity_window CHECK (start_time < end_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'Seckill activities';

CREATE TABLE t_seckill_order (
    id          BIGINT        NOT NULL AUTO_INCREMENT,
    user_id     BIGINT        NOT NULL,
    activity_id BIGINT        NOT NULL,
    order_no    VARCHAR(64)   NOT NULL,
    amount      DECIMAL(10,2) NOT NULL COMMENT 'Snapshot of seckill_price at order creation',
    status      TINYINT       NOT NULL DEFAULT 0 COMMENT '0=unpaid, 1=paid, 2=canceled',
    create_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    pay_time    DATETIME      DEFAULT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_user_activity (user_id, activity_id),
    UNIQUE KEY uk_order_no (order_no),
    KEY idx_order_activity_status (activity_id, status),
    KEY idx_order_status_create (status, create_time),
    KEY idx_order_user_create (user_id, create_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'Seckill orders (uk_order_user_activity is the final anti-duplicate guard)';
