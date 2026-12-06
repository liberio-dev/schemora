CREATE TABLE sip_mandates (
  id          BIGSERIAL     PRIMARY KEY,
  investor_id BIGINT        NOT NULL,
  scheme_code VARCHAR(20)   NOT NULL,
  amount      NUMERIC(12,2) NOT NULL,
  sip_day     SMALLINT      NOT NULL CHECK (sip_day BETWEEN 1 AND 28)
);
