-- Seed a few active seckill vouchers for local development and load testing.
-- The statements are idempotent: re-running this patch does not create duplicates.

INSERT INTO tb_voucher
    (shop_id, title, sub_title, rules, pay_value, actual_value, type, status, create_time, update_time)
SELECT 1, '美食限时秒杀券', '满50减30，限量100张', '仅限到店使用，每人限购1张',
       1990, 5000, 1, 1, NOW(), NOW()
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tb_voucher WHERE shop_id = 1 AND title = '美食限时秒杀券'
);

INSERT INTO tb_voucher
    (shop_id, title, sub_title, rules, pay_value, actual_value, type, status, create_time, update_time)
SELECT 2, '烤肉双人套餐秒杀券', '双人套餐低至5折', '工作日可用，需提前预约',
       2990, 6000, 1, 1, NOW(), NOW()
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tb_voucher WHERE shop_id = 2 AND title = '烤肉双人套餐秒杀券'
);

INSERT INTO tb_voucher
    (shop_id, title, sub_title, rules, pay_value, actual_value, type, status, create_time, update_time)
SELECT 3, '餐厅100元代金券秒杀', '限时立减40元', '周一至周日可用',
       6000, 10000, 1, 1, NOW(), NOW()
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tb_voucher WHERE shop_id = 3 AND title = '餐厅100元代金券秒杀'
);

INSERT INTO tb_voucher
    (shop_id, title, sub_title, rules, pay_value, actual_value, type, status, create_time, update_time)
SELECT 4, '下午茶套餐秒杀券', '两杯饮品加甜点', '每日14:00-18:00可用',
       1590, 3000, 1, 1, NOW(), NOW()
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tb_voucher WHERE shop_id = 4 AND title = '下午茶套餐秒杀券'
);

INSERT INTO tb_voucher
    (shop_id, title, sub_title, rules, pay_value, actual_value, type, status, create_time, update_time)
SELECT 5, '火锅满200减80秒杀券', '人气火锅专享', '每单限用一张，不与其他优惠同享',
       12000, 20000, 1, 1, NOW(), NOW()
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tb_voucher WHERE shop_id = 5 AND title = '火锅满200减80秒杀券'
);

INSERT INTO tb_seckill_voucher
    (voucher_id, stock, create_time, begin_time, end_time, update_time)
SELECT v.id, 100, NOW(), DATE_SUB(NOW(), INTERVAL 1 MINUTE), DATE_ADD(NOW(), INTERVAL 120 DAY), NOW()
FROM tb_voucher v
WHERE v.shop_id = 1 AND v.title = '美食限时秒杀券' AND v.type = 1
  AND NOT EXISTS (SELECT 1 FROM tb_seckill_voucher sv WHERE sv.voucher_id = v.id);

INSERT INTO tb_seckill_voucher
    (voucher_id, stock, create_time, begin_time, end_time, update_time)
SELECT v.id, 80, NOW(), DATE_SUB(NOW(), INTERVAL 1 MINUTE), DATE_ADD(NOW(), INTERVAL 120 DAY), NOW()
FROM tb_voucher v
WHERE v.shop_id = 2 AND v.title = '烤肉双人套餐秒杀券' AND v.type = 1
  AND NOT EXISTS (SELECT 1 FROM tb_seckill_voucher sv WHERE sv.voucher_id = v.id);

INSERT INTO tb_seckill_voucher
    (voucher_id, stock, create_time, begin_time, end_time, update_time)
SELECT v.id, 120, NOW(), DATE_SUB(NOW(), INTERVAL 1 MINUTE), DATE_ADD(NOW(), INTERVAL 120 DAY), NOW()
FROM tb_voucher v
WHERE v.shop_id = 3 AND v.title = '餐厅100元代金券秒杀' AND v.type = 1
  AND NOT EXISTS (SELECT 1 FROM tb_seckill_voucher sv WHERE sv.voucher_id = v.id);

INSERT INTO tb_seckill_voucher
    (voucher_id, stock, create_time, begin_time, end_time, update_time)
SELECT v.id, 60, NOW(), DATE_SUB(NOW(), INTERVAL 1 MINUTE), DATE_ADD(NOW(), INTERVAL 120 DAY), NOW()
FROM tb_voucher v
WHERE v.shop_id = 4 AND v.title = '下午茶套餐秒杀券' AND v.type = 1
  AND NOT EXISTS (SELECT 1 FROM tb_seckill_voucher sv WHERE sv.voucher_id = v.id);

INSERT INTO tb_seckill_voucher
    (voucher_id, stock, create_time, begin_time, end_time, update_time)
SELECT v.id, 200, NOW(), DATE_SUB(NOW(), INTERVAL 1 MINUTE), DATE_ADD(NOW(), INTERVAL 120 DAY), NOW()
FROM tb_voucher v
WHERE v.shop_id = 5 AND v.title = '火锅满200减80秒杀券' AND v.type = 1
  AND NOT EXISTS (SELECT 1 FROM tb_seckill_voucher sv WHERE sv.voucher_id = v.id);
