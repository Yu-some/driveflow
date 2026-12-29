-- 驾驶资格证件作为第三种私有文件用途，仅本人、总部审核人员可读。
ALTER TABLE file_asset DROP CHECK file_asset_chk_1;
ALTER TABLE file_asset ADD CONSTRAINT chk_file_asset_scope CHECK (scope IN ('VEHICLE','HANDOVER','LICENSE'));
