-- T18 冻结最终账单：门店验收归还时生成唯一账单号与账单快照，后续补退、解押与重试均引用 bill_no。
ALTER TABLE rental_order
    ADD COLUMN bill_no VARCHAR(48) NULL COMMENT '冻结账单号，验收归还时生成，未验收时为空' AFTER overdue_amount,
    ADD COLUMN final_bill_snapshot JSON NULL COMMENT '最终账单冻结快照：应收、净已付、待补/待退、分项与冻结时刻' AFTER bill_no,
    ADD COLUMN bill_frozen_at DATETIME(3) NULL COMMENT '账单冻结时刻' AFTER final_bill_snapshot,
    ADD UNIQUE KEY uk_rental_order_bill_no (bill_no);
