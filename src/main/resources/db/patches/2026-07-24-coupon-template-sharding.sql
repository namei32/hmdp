-- Execute once on the MySQL instance before enabling the `sharding` Maven/Spring profile.
-- The logical table `tb_coupon_template` is routed to 2 databases × 4 tables by merchant_id.
CREATE DATABASE IF NOT EXISTS `hmdp_0` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `hmdp_1` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `hmdp_0`.`tb_coupon_template_0` (
  `id` bigint NOT NULL,
  `merchant_id` bigint NOT NULL,
  `title` varchar(255) NOT NULL,
  `sub_title` varchar(255) DEFAULT NULL,
  `rules` varchar(1024) DEFAULT NULL,
  `pay_value` bigint DEFAULT NULL,
  `actual_value` bigint DEFAULT NULL,
  `type` tinyint NOT NULL DEFAULT 0,
  `stock` int NOT NULL DEFAULT 0,
  `begin_time` datetime DEFAULT NULL,
  `end_time` datetime DEFAULT NULL,
  `status` tinyint NOT NULL DEFAULT 1,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_merchant_id` (`merchant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `hmdp_0`.`tb_coupon_template_1` LIKE `hmdp_0`.`tb_coupon_template_0`;
CREATE TABLE IF NOT EXISTS `hmdp_0`.`tb_coupon_template_2` LIKE `hmdp_0`.`tb_coupon_template_0`;
CREATE TABLE IF NOT EXISTS `hmdp_0`.`tb_coupon_template_3` LIKE `hmdp_0`.`tb_coupon_template_0`;
CREATE TABLE IF NOT EXISTS `hmdp_1`.`tb_coupon_template_0` LIKE `hmdp_0`.`tb_coupon_template_0`;
CREATE TABLE IF NOT EXISTS `hmdp_1`.`tb_coupon_template_1` LIKE `hmdp_0`.`tb_coupon_template_0`;
CREATE TABLE IF NOT EXISTS `hmdp_1`.`tb_coupon_template_2` LIKE `hmdp_0`.`tb_coupon_template_0`;
CREATE TABLE IF NOT EXISTS `hmdp_1`.`tb_coupon_template_3` LIKE `hmdp_0`.`tb_coupon_template_0`;
