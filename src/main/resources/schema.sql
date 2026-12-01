-- DATETIME(3) 保存的时间统一按 UTC 解释，由应用在写入前完成时区转换。
CREATE TABLE IF NOT EXISTS coupon_activity (
    id BIGINT NOT NULL AUTO_INCREMENT,
    name VARCHAR(100) NOT NULL,
    total_stock INT NOT NULL,
    start_time DATETIME(3) NOT NULL,
    end_time DATETIME(3) NOT NULL,
    create_time DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT ck_coupon_activity_stock CHECK (total_stock > 0),
    CONSTRAINT ck_coupon_activity_window CHECK (end_time > start_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- PROCESSING 只在决议事务内存在，库存和领取记录必须与终态一并提交。
CREATE TABLE IF NOT EXISTS mq_consume_log (
    message_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    activity_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    failure_reason VARCHAR(32),
    create_time DATETIME(3) NOT NULL,
    PRIMARY KEY (message_id),
    KEY idx_consume_activity_user_time (activity_id, user_id, create_time, message_id),
    CONSTRAINT fk_consume_activity FOREIGN KEY (activity_id) REFERENCES coupon_activity (id),
    CONSTRAINT ck_consume_status CHECK (status IN ('PROCESSING', 'APPLIED', 'CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS coupon_stock (
    activity_id BIGINT NOT NULL,
    remain_stock INT NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (activity_id),
    CONSTRAINT fk_coupon_stock_activity FOREIGN KEY (activity_id) REFERENCES coupon_activity (id),
    CONSTRAINT ck_coupon_stock_remain CHECK (remain_stock >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 活动与用户的联合唯一索引兜底一人一券，请求 ID 的唯一索引保护单次领取记录。
CREATE TABLE IF NOT EXISTS user_coupon (
    id BIGINT NOT NULL AUTO_INCREMENT,
    activity_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) NOT NULL,
    create_time DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_user_coupon_activity_user UNIQUE (activity_id, user_id),
    CONSTRAINT uq_user_coupon_request UNIQUE (request_id),
    CONSTRAINT fk_user_coupon_activity FOREIGN KEY (activity_id) REFERENCES coupon_activity (id),
    CONSTRAINT ck_user_coupon_user CHECK (user_id > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
