-- Without this, the client that runs this script reads it as latin1
SET NAMES utf8mb4;
SET GLOBAL log_bin_trust_function_creators = 1;
CREATE DATABASE shop CHARACTER SET utf8mb4;
USE shop;
CREATE TABLE customers (id bigint PRIMARY KEY, name varchar(100) NOT NULL, email varchar(100) UNIQUE) COMMENT='顧客';
CREATE TABLE orders (id int AUTO_INCREMENT PRIMARY KEY, customer_id bigint NOT NULL, status varchar(20) DEFAULT 'new' COMMENT '状態', amount decimal(12,2), created_at datetime,
  INDEX orders_status_idx (status, created_at), CONSTRAINT orders_customer_fk FOREIGN KEY (customer_id) REFERENCES customers(id));
CREATE VIEW paid_orders AS SELECT * FROM orders WHERE status = 'paid';
CREATE TABLE parcels (id int PRIMARY KEY, st enum('packed', 'in transit', 'customer''s') NOT NULL, sz char(1) COMMENT 'How big the box is', CONSTRAINT parcels_sz_ck CHECK (sz IN ('S', 'L')))
  COMMENT='Boxes on the way to a customer';
CREATE TABLE `dot.ted` (e enum('a\\b', 'c\nd'));
CREATE TABLE `Odd ``Name` (`Some Col` int); INSERT INTO `Odd ``Name` VALUES (7);
CREATE TABLE my_isam (id int) ENGINE=MyISAM; INSERT INTO my_isam VALUES (1);
SET SESSION cte_max_recursion_depth = 10000;
INSERT INTO customers WITH RECURSIVE g(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM g WHERE n < 3000) SELECT n, CONCAT('customer ', n), CONCAT('c', n, '@example.com') FROM g;
INSERT INTO orders (customer_id, status, amount, created_at) WITH RECURSIVE g(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM g WHERE n < 5000) SELECT 1 + n % 3000, IF(n % 2 = 0, 'paid', 'new'), n * 1.5, '2026-12-01' + INTERVAL n MINUTE FROM g;
CREATE TABLE types_t (b tinyint(1), i8 bigint unsigned, n decimal(30,3), f8 double, t text, ba varbinary(10), j json, d date, ts datetime(3), bt bit(4), y year);
INSERT INTO types_t VALUES (2, 18446744073709551615, 12345678901234567890.123, 0.1, '日本語 😀', x'0102', '{"a": 1}', '2026-12-24', '2026-12-24 01:02:03.456', b'1010', 2026), (null, 1, 10.50, null, '', null, null, null, null, null, null);
DELIMITER //
CREATE FUNCTION add_tax(amount decimal(12,2), rate decimal(4,2)) RETURNS decimal(12,2) DETERMINISTIC RETURN amount * (1 + rate)//
CREATE FUNCTION sneaky_write() RETURNS int MODIFIES SQL DATA BEGIN INSERT INTO my_isam VALUES (99); RETURN 1; END//
CREATE PROCEDURE close_orders(IN before_at datetime, OUT n int) BEGIN UPDATE orders SET status = 'closed' WHERE created_at < before_at; SET n = ROW_COUNT(); END//
DELIMITER ;
CREATE USER ro@'%' IDENTIFIED BY 'ro-secret-pw', rw@'%' IDENTIFIED BY 'rw-secret-pw', rolero@'%' IDENTIFIED BY 'ro-secret-pw', rolerw@'%' IDENTIFIED BY 'ro-secret-pw', colw@'%' IDENTIFIED BY 'ro-secret-pw';
GRANT SELECT, SHOW VIEW ON shop.* TO ro@'%';
GRANT ALL ON shop.* TO rw@'%';
CREATE ROLE readers, writers, nested;
GRANT SELECT ON shop.* TO readers;
GRANT INSERT ON shop.orders TO writers;
GRANT writers TO nested;
GRANT readers TO rolero@'%';
GRANT nested TO rolerw@'%';
SET DEFAULT ROLE ALL TO rolero@'%', rolerw@'%';
GRANT SELECT, UPDATE (status) ON shop.orders TO colw@'%';
