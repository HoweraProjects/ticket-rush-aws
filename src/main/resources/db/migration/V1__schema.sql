-- 來源：實作規格書第 4 節（V1__schema.sql）

CREATE TABLE app_user (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username      text        NOT NULL UNIQUE,
    password_hash text        NOT NULL,
    role          text        NOT NULL CHECK (role IN ('BUYER', 'ADMIN')),
    created_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE event (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name          text        NOT NULL,
    venue         text        NOT NULL DEFAULT '',
    sale_start_at timestamptz NOT NULL,
    sale_end_at   timestamptz NOT NULL,
    status        text        NOT NULL CHECK (status IN ('PUBLISHED', 'CLOSED')),
    created_at    timestamptz NOT NULL DEFAULT now(),
    CHECK (sale_end_at > sale_start_at)
);

CREATE TABLE ticket_type (
    id           bigint  GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id     bigint  NOT NULL REFERENCES event (id),
    name         text    NOT NULL,
    price_amount integer NOT NULL CHECK (price_amount >= 0),
    currency     char(3) NOT NULL DEFAULT 'TWD',
    UNIQUE (event_id, name)
);

CREATE TABLE inventory (
    ticket_type_id bigint      PRIMARY KEY REFERENCES ticket_type (id),
    capacity       integer     NOT NULL CHECK (capacity >= 0),
    available      integer     NOT NULL,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CHECK (available >= 0 AND available <= capacity)
);

-- 訂單就是搶票請求的紀錄：只有成功保留才會寫入
CREATE TABLE ticket_order (
    id             bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        bigint      NOT NULL REFERENCES app_user (id),
    request_key    text        NOT NULL,
    payload_hash   text        NOT NULL,
    ticket_type_id bigint      NOT NULL REFERENCES ticket_type (id),
    quantity       smallint    NOT NULL DEFAULT 1 CHECK (quantity = 1),
    amount         integer     NOT NULL,
    currency       char(3)     NOT NULL,
    status         text        NOT NULL CHECK (status IN ('HELD', 'CONFIRMED', 'EXPIRED')),
    expires_at     timestamptz NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT clock_timestamp(),
    confirmed_at   timestamptz,
    expired_at     timestamptz,
    node_id        text        NOT NULL,
    UNIQUE (user_id, request_key),
    CHECK ((status = 'CONFIRMED') = (confirmed_at IS NOT NULL)),
    CHECK ((status = 'EXPIRED') = (expired_at IS NOT NULL))
);
CREATE INDEX ticket_order_held_due ON ticket_order (expires_at) WHERE status = 'HELD';
CREATE INDEX ticket_order_by_user  ON ticket_order (user_id, id DESC);
CREATE INDEX ticket_order_by_type  ON ticket_order (ticket_type_id, status);

CREATE TABLE payment (
    id            uuid        PRIMARY KEY,
    order_id      bigint      NOT NULL REFERENCES ticket_order (id),
    amount        integer     NOT NULL,
    currency      char(3)     NOT NULL,
    status        text        NOT NULL CHECK (status IN
                  ('PENDING', 'SUCCEEDED', 'FAILED', 'REFUND_REQUIRED', 'REFUNDED')),
    status_reason text,
    created_at    timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at  timestamptz
);
-- 一張訂單同時最多一筆待付款、最多一筆成功付款
CREATE UNIQUE INDEX payment_one_pending   ON payment (order_id) WHERE status = 'PENDING';
CREATE UNIQUE INDEX payment_one_succeeded ON payment (order_id) WHERE status = 'SUCCEEDED';

CREATE TABLE payment_event (
    event_id    text        PRIMARY KEY,
    payment_id  uuid        NOT NULL REFERENCES payment (id),
    event_type  text        NOT NULL CHECK (event_type IN ('payment.succeeded', 'payment.failed')),
    amount      integer     NOT NULL,
    currency    char(3)     NOT NULL,
    outcome     text,       -- 交易提交前一定填入：APPLIED／LATE_REFUND_REQUIRED／IGNORED_NOT_PENDING／AMOUNT_MISMATCH
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    node_id     text        NOT NULL
);
