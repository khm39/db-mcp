-- An ERP database with short, old-fashioned names, as companies often have them.
-- What a table or a code means is written only in comments, constraints, types and views.
DROP SCHEMA public CASCADE;
CREATE SCHEMA sales;
CREATE SCHEMA inv;
CREATE SCHEMA hr;
CREATE SCHEMA billing;
CREATE SCHEMA legacy;

CREATE TABLE hr.m_dpt (dpt_cd varchar(4) PRIMARY KEY, dpt_nm text NOT NULL);
COMMENT ON TABLE hr.m_dpt IS 'Department master';
CREATE TABLE hr.m_emp (emp_cd varchar(6) PRIMARY KEY, emp_nm text NOT NULL, dpt_cd varchar(4) NOT NULL REFERENCES hr.m_dpt,
  mgr_cd varchar(6) REFERENCES hr.m_emp, hire_dt date NOT NULL);
COMMENT ON TABLE hr.m_emp IS 'Employee master';
COMMENT ON COLUMN hr.m_emp.mgr_cd IS 'Direct manager';

CREATE TABLE sales.m_rgn (rgn_cd varchar(3) PRIMARY KEY, rgn_nm text NOT NULL);
COMMENT ON TABLE sales.m_rgn IS 'Sales region master';
CREATE TABLE sales.m_cust (cust_cd varchar(8) PRIMARY KEY, cust_nm text NOT NULL, st_kb char(1) NOT NULL CHECK (st_kb IN ('1', '2', '9')),
  tel_no text, mbl_no text, brdt date, rgn_cd varchar(3) NOT NULL REFERENCES sales.m_rgn, emp_cd varchar(6) REFERENCES hr.m_emp, reg_dt date NOT NULL);
COMMENT ON TABLE sales.m_cust IS 'Customer master';
COMMENT ON COLUMN sales.m_cust.st_kb IS 'Account status. 1: active, 2: suspended, 9: closed';
COMMENT ON COLUMN sales.m_cust.tel_no IS 'Landline phone number';
COMMENT ON COLUMN sales.m_cust.mbl_no IS 'Mobile phone number';
COMMENT ON COLUMN sales.m_cust.brdt IS 'Date of birth';
COMMENT ON COLUMN sales.m_cust.emp_cd IS 'Account manager';

CREATE TABLE inv.m_ctg (ctg_cd varchar(4) PRIMARY KEY, ctg_nm text NOT NULL);
COMMENT ON TABLE inv.m_ctg IS 'Product category master';
CREATE TABLE inv.m_prd (prd_cd varchar(6) PRIMARY KEY, prd_nm text NOT NULL, ctg_cd varchar(4) NOT NULL REFERENCES inv.m_ctg, lst_prc numeric(10,2) NOT NULL,
  dsc_fg boolean NOT NULL DEFAULT false, attrs jsonb NOT NULL DEFAULT '{}');
COMMENT ON TABLE inv.m_prd IS 'Product master';
COMMENT ON COLUMN inv.m_prd.lst_prc IS 'List price';
COMMENT ON COLUMN inv.m_prd.dsc_fg IS 'Discontinued';
COMMENT ON COLUMN inv.m_prd.attrs IS 'Free attributes of the product, by name';
CREATE TABLE inv.m_wh (wh_cd varchar(3) PRIMARY KEY, wh_nm text NOT NULL, wh_tp varchar(10) NOT NULL CONSTRAINT m_wh_tp_ck CHECK (wh_tp IN ('DRY', 'CHL', 'FRZ')));
COMMENT ON TABLE inv.m_wh IS 'Warehouse master';
CREATE TABLE inv.t_stk (wh_cd varchar(3) REFERENCES inv.m_wh, prd_cd varchar(6) REFERENCES inv.m_prd, qty int NOT NULL, sft_qty int NOT NULL, PRIMARY KEY (wh_cd, prd_cd));
COMMENT ON TABLE inv.t_stk IS 'Stock on hand';
COMMENT ON COLUMN inv.t_stk.sft_qty IS 'Safety stock level';

CREATE TABLE sales.t_ord (ord_no int PRIMARY KEY, cust_cd varchar(8) NOT NULL REFERENCES sales.m_cust, ord_dt date NOT NULL,
  st_cd varchar(3) NOT NULL CHECK (st_cd IN ('NEW', 'CNF', 'SHP', 'DLV', 'CXL', 'RTN')), prio smallint NOT NULL CONSTRAINT t_ord_prio_ck CHECK (prio IN (1, 2, 3, 5, 8)),
  emp_cd varchar(6) REFERENCES hr.m_emp);
COMMENT ON TABLE sales.t_ord IS 'Sales order header';
COMMENT ON COLUMN sales.t_ord.st_cd IS 'Order status. NEW: received, CNF: confirmed, SHP: shipped, DLV: delivered, CXL: cancelled, RTN: returned';
COMMENT ON COLUMN sales.t_ord.prio IS 'Handling priority';
COMMENT ON COLUMN sales.t_ord.emp_cd IS 'Employee who handled the order';
CREATE TABLE sales.t_ord_dtl (ord_no int REFERENCES sales.t_ord, ln_no int, prd_cd varchar(6) NOT NULL REFERENCES inv.m_prd, qty int NOT NULL CHECK (qty > 0),
  unt_prc numeric(10,2) NOT NULL, dsc_rt numeric(4,3) NOT NULL DEFAULT 0 CONSTRAINT t_ord_dtl_dsc_ck CHECK (dsc_rt >= 0 AND dsc_rt <= 0.35), PRIMARY KEY (ord_no, ln_no));
COMMENT ON TABLE sales.t_ord_dtl IS 'Sales order lines';
COMMENT ON COLUMN sales.t_ord_dtl.dsc_rt IS 'Discount rate';
CREATE TABLE sales.t_clm (clm_no int PRIMARY KEY, cust_cd varchar(8) NOT NULL REFERENCES sales.m_cust, rcv_dt date NOT NULL, cls_dt date, txt text);
COMMENT ON TABLE sales.t_clm IS 'Customer complaints';
COMMENT ON COLUMN sales.t_clm.cls_dt IS 'Date the complaint was resolved. NULL until then';

CREATE TYPE inv.shp_state AS ENUM ('packed', 'handed_over', 'in_transit', 'delivered', 'held_at_customs', 'lost');
CREATE TABLE inv.t_shp (shp_no int PRIMARY KEY, ord_no int NOT NULL REFERENCES sales.t_ord, wh_cd varchar(3) NOT NULL REFERENCES inv.m_wh, shp_dt date NOT NULL, stt inv.shp_state NOT NULL);
COMMENT ON TABLE inv.t_shp IS 'Shipments';

CREATE TABLE billing.t_inv (inv_no int PRIMARY KEY, ord_no int NOT NULL REFERENCES sales.t_ord, amt numeric(12,2) NOT NULL, due_dt date NOT NULL, pd_dt date,
  stt text NOT NULL CONSTRAINT t_inv_stt_ck CHECK (stt IN ('open', 'paid', 'dunning', 'written_off')));
COMMENT ON TABLE billing.t_inv IS 'Invoices';
COMMENT ON COLUMN billing.t_inv.pd_dt IS 'Payment date';
CREATE FUNCTION billing.f_late_fee(amt numeric, days_late int) RETURNS numeric LANGUAGE sql IMMUTABLE AS
  $$SELECT round(amt * 0.0004 * greatest(days_late - 10, 0) + 25, 2)$$;
COMMENT ON FUNCTION billing.f_late_fee IS 'Fee for an invoice that is paid late';

CREATE TABLE legacy.m_shi (shi_cd varchar(5) PRIMARY KEY, shi_mei text NOT NULL, tori_kb char(1) NOT NULL);
COMMENT ON TABLE legacy.m_shi IS '仕入先マスタ';
COMMENT ON COLUMN legacy.m_shi.shi_mei IS '仕入先名';
COMMENT ON COLUMN legacy.m_shi.tori_kb IS '取引区分 1:取引中 2:取引停止 3:休眠';
CREATE TABLE legacy."OrderNote" ("NoteId" int PRIMARY KEY, "OrderNo" int NOT NULL, "Body" text NOT NULL);
COMMENT ON TABLE legacy."OrderNote" IS 'Notes the call center took about orders';

CREATE VIEW sales.v_net_sls AS
  SELECT o.ord_dt, sum(d.qty * d.unt_prc * (1 - d.dsc_rt)) AS net_amt FROM sales.t_ord o JOIN sales.t_ord_dtl d USING (ord_no)
  WHERE o.st_cd NOT IN ('CXL', 'RTN', 'NEW') GROUP BY o.ord_dt;
COMMENT ON VIEW sales.v_net_sls IS 'Net sales by day';
CREATE VIEW sales.v_act_cust AS
  SELECT c.* FROM sales.m_cust c WHERE c.st_kb = '1' AND EXISTS (SELECT 1 FROM sales.t_ord o WHERE o.cust_cd = c.cust_cd AND o.ord_dt >= DATE '2026-04-15');
COMMENT ON VIEW sales.v_act_cust IS 'Customers who buy regularly';

INSERT INTO hr.m_dpt VALUES ('D01', 'Sales East'), ('D02', 'Sales West'), ('D03', 'Logistics'), ('D04', 'Finance');
INSERT INTO hr.m_emp SELECT 'E' || lpad(g::text, 4, '0'), (ARRAY['Aoki','Baba','Chiba','Doi','Endo','Fujii','Goto','Hara','Ito','Kato'])[1 + g % 10] || ' ' || (ARRAY['Ren','Sora','Yui','Mio'])[1 + g / 10],
  'D0' || 1 + g % 4, CASE WHEN g > 5 THEN 'E' || lpad((1 + g % 5)::text, 4, '0') END, DATE '2015-04-01' + g * 40 FROM generate_series(1, 39) g;
INSERT INTO sales.m_rgn VALUES ('R01', 'Hokkaido'), ('R02', 'Tohoku'), ('R03', 'Kanto'), ('R04', 'Chubu'), ('R05', 'Kansai'), ('R06', 'Kyushu');
INSERT INTO sales.m_cust SELECT 'C' || lpad(g::text, 7, '0'), 'Customer ' || g, CASE WHEN g % 13 = 0 THEN '9' WHEN g % 7 = 0 THEN '2' ELSE '1' END,
  '03-0000-' || lpad(g::text, 4, '0'), CASE WHEN g % 3 <> 0 THEN '090-0000-' || lpad(g::text, 4, '0') END, DATE '1960-01-01' + g * 23, 'R0' || 1 + g % 6,
  'E' || lpad((6 + g % 30)::text, 4, '0'), DATE '2020-01-01' + g FROM generate_series(1, 800) g;
INSERT INTO inv.m_ctg VALUES ('K01', 'Tea'), ('K02', 'Coffee'), ('K03', 'Sweets'), ('K04', 'Noodles'), ('K05', 'Seasonings');
INSERT INTO inv.m_prd SELECT 'P' || lpad(g::text, 4, '0'), 'Product ' || g, 'K0' || 1 + g % 5, 100 + (g * 37) % 900, g % 11 = 0,
  jsonb_strip_nulls(jsonb_build_object('weight_g', 50 + g, 'organic', CASE WHEN g % 9 = 0 THEN g % 2 = 0 END, 'origin', CASE WHEN g % 4 = 0 THEN 'JP' END)) FROM generate_series(1, 240) g;
INSERT INTO inv.m_wh VALUES ('W01', 'Tokyo', 'DRY'), ('W02', 'Osaka', 'DRY'), ('W03', 'Sapporo', 'FRZ'), ('W04', 'Fukuoka', 'DRY');
INSERT INTO inv.t_stk SELECT 'W0' || w, 'P' || lpad(g::text, 4, '0'), (g * 7 + w * 13) % 90, 10 + (g * w) % 25 FROM generate_series(1, 240) g, generate_series(1, 4) w;
INSERT INTO sales.t_ord SELECT g, 'C' || lpad((1 + (g * 17) % 800)::text, 7, '0'), DATE '2025-07-01' + g / 8,
  CASE WHEN g % 19 = 0 THEN 'RTN' WHEN g % 10 = 3 THEN 'CXL' WHEN g > 3900 THEN 'NEW' WHEN g > 3800 THEN 'CNF' WHEN g > 3700 THEN 'SHP' ELSE 'DLV' END, 1 + g % 3,
  CASE WHEN g % 133 = 0 THEN 'E0018' ELSE 'E' || lpad((6 + (g * g) % 31)::text, 4, '0') END FROM generate_series(1, 4000) g;
INSERT INTO sales.t_ord_dtl SELECT o, l, 'P' || lpad((1 + (o * l * 7) % 240)::text, 4, '0'), 1 + (o + l) % 9, 100 + ((o * 31 + l) % 80) * 10, (o % 6) * 0.05 FROM generate_series(1, 4000) o, generate_series(1, 3) l;
INSERT INTO sales.t_clm SELECT g, 'C' || lpad((g * 3)::text, 7, '0'), DATE '2026-01-01' + g, CASE WHEN g % 5 <> 0 THEN DATE '2026-01-10' + g END, 'Complaint ' || g FROM generate_series(1, 214) g;
INSERT INTO inv.t_shp SELECT g, g, 'W0' || 1 + g % 4, DATE '2025-07-03' + g / 8,
  (CASE WHEN g % 97 = 0 THEN 'lost' WHEN g > 3600 THEN 'in_transit' WHEN g > 3500 THEN 'handed_over' WHEN g > 3450 THEN 'packed' ELSE 'delivered' END)::inv.shp_state FROM generate_series(1, 3700) g;
INSERT INTO billing.t_inv SELECT g, g, 1000 + g, DATE '2025-08-01' + g / 8, CASE WHEN g % 23 <> 0 THEN DATE '2025-07-20' + g / 8 END,
  CASE WHEN g % 23 <> 0 THEN 'paid' WHEN g % 5 = 0 THEN 'written_off' ELSE 'open' END FROM generate_series(1, 3700) g;
INSERT INTO legacy.m_shi SELECT 'S' || lpad(g::text, 4, '0'), '仕入先' || g, CASE WHEN g % 8 = 0 THEN '2' WHEN g % 5 = 0 THEN '3' ELSE '1' END FROM generate_series(1, 150) g;
INSERT INTO legacy."OrderNote" SELECT g, g * 2, CASE WHEN g * 2 = 1234 THEN 'Leave the parcel with the neighbour in flat 7' ELSE 'Called about order ' || g * 2 END FROM generate_series(1, 1500) g;

-- Tables that no question needs. Some have the obvious name but hold old or temporary data.
CREATE TABLE sales.customer_tmp AS SELECT cust_cd AS customer_code, cust_nm AS name, mbl_no AS phone FROM sales.m_cust WHERE false;
COMMENT ON TABLE sales.customer_tmp IS 'Work table of the CSV import. Empty except while importing';
CREATE TABLE legacy.orders_2019 (id int PRIMARY KEY, customer text, status text, total numeric);
COMMENT ON TABLE legacy.orders_2019 IS 'Orders of the system used until 2019. Not in sales.t_ord';
INSERT INTO legacy.orders_2019 SELECT g, 'x' || g, CASE WHEN g % 2 = 0 THEN 'cancelled' ELSE 'done' END, g FROM generate_series(1, 90) g;
DO $$
DECLARE
  t text[];
BEGIN
  FOREACH t SLICE 1 IN ARRAY ARRAY[
    ['sales','m_cust_grp','Customer group'], ['sales','m_dlv_plc','Delivery address'], ['sales','m_pay_trm','Payment terms'], ['sales','m_cmpgn','Campaign'],
    ['sales','t_qt','Quotation header'], ['sales','t_qt_dtl','Quotation lines'], ['sales','t_vst','Sales visit report'], ['sales','t_tgt','Monthly sales target'],
    ['sales','t_cpn','Coupon'], ['sales','t_cpn_use','Coupon use'], ['sales','h_cust','Change history of the customer master'], ['sales','w_ord_imp','Work table of the order import'],
    ['inv','m_mkr','Manufacturer'], ['inv','m_unt','Unit of measure'], ['inv','m_loc','Shelf location'], ['inv','m_crr','Carrier'], ['inv','t_rcv','Goods receipt header'],
    ['inv','t_rcv_dtl','Goods receipt lines'], ['inv','t_mv','Stock movement'], ['inv','t_cnt','Stocktaking'], ['inv','t_lot','Lot'], ['inv','t_adj','Stock adjustment'], ['inv','h_prd','Change history of the product master'],
    ['hr','m_pos','Job position'], ['hr','m_qlf','Qualification'], ['hr','t_att','Attendance'], ['hr','t_lv','Leave request'], ['hr','t_trn','Training record'], ['hr','t_evl','Performance review'], ['hr','h_emp','Change history of the employee master'],
    ['billing','m_bnk','Bank'], ['billing','m_acc','Account title'], ['billing','m_tax','Tax rate'], ['billing','t_rcp','Receipt'], ['billing','t_jrn','Journal entry header'], ['billing','t_jrn_dtl','Journal entry lines'],
    ['billing','t_crn','Credit note'], ['billing','t_bdg','Budget'], ['billing','t_cls','Monthly closing'], ['billing','w_bnk_imp','Work table of the bank statement import'],
    ['legacy','m_kbn','区分マスタ'], ['legacy','m_tani','単位マスタ'], ['legacy','t_hatchu','発注'], ['legacy','t_nyuka','入荷'], ['legacy','t_shiharai','支払'], ['legacy','w_shime','締め処理用']]
  LOOP
    EXECUTE format('CREATE TABLE %I.%I (id int PRIMARY KEY, cd varchar(10) NOT NULL, nm text, vl numeric(12,2), upd_dt timestamp NOT NULL DEFAULT now(), upd_by varchar(6))', t[1], t[2]);
    EXECUTE format('COMMENT ON TABLE %I.%I IS %L', t[1], t[2], t[3]);
    EXECUTE format('INSERT INTO %I.%I (id, cd, nm, vl) SELECT g, ''X'' || g, ''Item '' || g, g * 10 FROM generate_series(1, 5) g', t[1], t[2]);
  END LOOP;
END
$$;

GRANT USAGE ON SCHEMA sales, inv, hr, billing, legacy TO ro, rw;
GRANT SELECT ON ALL TABLES IN SCHEMA sales, inv, hr, billing, legacy TO ro, rw;
GRANT INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA sales, inv, hr, billing, legacy TO rw;
