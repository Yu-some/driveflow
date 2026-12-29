-- A: keep the applied coupon on the order after the wallet returns it.
ALTER TABLE rental_order
    ADD COLUMN coupon_code VARCHAR(32) NULL COMMENT 'Coupon code captured at booking';
