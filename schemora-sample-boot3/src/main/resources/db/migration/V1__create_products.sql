CREATE TABLE products (
  id          BIGSERIAL     PRIMARY KEY,
  category_id BIGINT        NOT NULL,
  sku         VARCHAR(20)   NOT NULL,
  amount      NUMERIC(12,2) NOT NULL,
  stock_qty   SMALLINT      NOT NULL CHECK (stock_qty >= 0)
);
