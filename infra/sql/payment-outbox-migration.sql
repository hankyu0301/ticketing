-- 기존 payments 테이블이 있는 환경에만 1회 적용한다.
-- 결제 쓰기를 중단하고 구형 큐와 미완료 결제를 먼저 정리한다.
-- application DB를 지정하고 오류 발생 시 멈추는 클라이언트로 실행한다.
-- 기존 attempt_id 또는 payment_outbox가 있다면 적용 이력을 먼저 확인한다.
DELIMITER //
BEGIN NOT ATOMIC
    IF EXISTS (SELECT 1 FROM payments WHERE status = 'PENDING') THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Resolve PENDING payments before migrating the payment outbox';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = 'payment_outbox') THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'payment_outbox already exists';
    END IF;
END//
DELIMITER ;

ALTER TABLE payments ADD COLUMN attempt_id CHAR(36) NULL AFTER payment_id;

-- 기존 결제에는 새 발행 이벤트를 만들지 않는다. 고정된 PK로 고유한 이관용 식별자를 만든다.
UPDATE payments
SET attempt_id = CONCAT('legacy-', payment_id)
WHERE attempt_id IS NULL;

ALTER TABLE payments MODIFY COLUMN attempt_id CHAR(36) NOT NULL COMMENT 'current payment attempt';

CREATE TABLE payment_outbox (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_id CHAR(36) NOT NULL,
    payment_id BIGINT NOT NULL,
    attempt_id CHAR(36) NOT NULL,
    event_type VARCHAR(50) NOT NULL,
    schema_version INT NOT NULL,
    payload JSON NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'READY',
    attempt_count INT NOT NULL DEFAULT 0,
    available_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    claim_token CHAR(36) DEFAULT NULL,
    locked_until DATETIME(6) DEFAULT NULL,
    last_error VARCHAR(2000) DEFAULT NULL,
    published_at DATETIME(6) DEFAULT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_payment_outbox_payment FOREIGN KEY (payment_id) REFERENCES payments(payment_id),
    CONSTRAINT uk_payment_outbox_event UNIQUE (event_id),
    CONSTRAINT uk_payment_outbox_attempt UNIQUE (payment_id, attempt_id, event_type),
    INDEX idx_payment_outbox_ready (status, available_at, id),
    INDEX idx_payment_outbox_expired (status, locked_until, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='payment publication outbox';
