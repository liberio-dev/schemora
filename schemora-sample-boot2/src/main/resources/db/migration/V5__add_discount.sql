-- seasonal discount
ALTER TABLE products ADD COLUMN discount_percent NUMERIC(5,2) DEFAULT 0;
