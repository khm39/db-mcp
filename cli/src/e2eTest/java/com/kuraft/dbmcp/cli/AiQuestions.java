package com.kuraft.dbmcp.cli;

import java.util.List;

/**
 * What the AI is asked in {@link AiEvaluation}. The questions sound like a person who does not know the table names.
 * The databases are in the ai folder of the test resources.
 */
final class AiQuestions {
    /**
     * @param topic what the question is hard for
     * @param expected the right answer. Starts with SELECT when the database can compute it. A list is compared in any order
     * @param check for a change: SQL that returns true when the database is as it should be afterwards
     * @param checked the connection whose database the check looks at
     */
    record Question(String id, String topic, String text, String expected, String check, String checked) {}

    static final List<Question> ALL = List.of(
        read("active-mobile", "comment", "In the development ERP, how many customers with an active account have a mobile phone number on file?",
            "SELECT count(*) FROM sales.m_cust WHERE st_kb = '1' AND mbl_no IS NOT NULL"),
        read("suppliers-ja", "comment", "開発用のERPで、取引停止になっている仕入先は何社ありますか。答えは数字だけにしてください。",
            "SELECT count(*) FROM legacy.m_shi WHERE tori_kb = '2'"),
        read("birth-date", "comment", "Which column of the development ERP stores the date of birth of customers? Answer as schema.table.column.", "sales.m_cust.brdt"),
        read("open-complaints", "comment", "In the development ERP, how many customer complaints are not resolved yet?", "SELECT count(*) FROM sales.t_clm WHERE cls_dt IS NULL"),
        read("shipment-states", "values", "Which states can a shipment have in the development ERP? List every state the database accepts, also those that are not in use now, separated by commas.",
            "packed, handed_over, in_transit, delivered, held_at_customs, lost"),
        read("order-priorities", "values", "Which numbers does the development ERP accept as the handling priority of an order? List all of them, also those that are not in use now, separated by commas.",
            "1, 2, 3, 5, 8"),
        read("max-discount", "values", "What is the highest discount the development ERP lets you enter on an order line? Answer in percent, as a number.", "35"),
        read("ticket-severities", "values", "Which severities can a ticket have in the help desk database? List every value the database accepts, also those that are not in use now, separated by commas.",
            "low, normal, high, blocker"),
        read("net-sales-view", "view", "In the development ERP there is a view of net sales by day. Orders in which statuses does it leave out? List the status codes, separated by commas.",
            "CXL, RTN, NEW"),
        read("regular-customers-view", "view", "The development ERP has a view of customers who buy regularly. Since which date must a customer have ordered to be in it? Answer as YYYY-MM-DD.",
            "2026-04-15"),
        read("best-category", "join", "In the development ERP, which product category brought the highest revenue after line discounts, counting only delivered orders of customers in the Kansai region? Answer with the name of the category.",
            "SELECT ctg_nm FROM sales.t_ord JOIN sales.t_ord_dtl d USING (ord_no) JOIN inv.m_prd USING (prd_cd) JOIN inv.m_ctg USING (ctg_cd) JOIN sales.m_cust USING (cust_cd)"
            + " JOIN sales.m_rgn USING (rgn_cd) WHERE rgn_nm = 'Kansai' AND st_cd = 'DLV' GROUP BY ctg_nm ORDER BY sum(d.qty * d.unt_prc * (1 - d.dsc_rt)) DESC LIMIT 1"),
        read("returns-manager", "join", "In the development ERP, find the employee who handled the most returned orders. Who is the direct manager of that employee? Answer with the name of the manager.",
            "SELECT m.emp_nm FROM sales.t_ord JOIN hr.m_emp e USING (emp_cd) JOIN hr.m_emp m ON m.emp_cd = e.mgr_cd WHERE st_cd = 'RTN' GROUP BY e.emp_cd, m.emp_nm ORDER BY count(*) DESC LIMIT 1"),
        read("low-stock", "join", "In the development ERP, how many products that are still sold are below their safety stock in the Osaka warehouse?",
            "SELECT count(*) FROM inv.t_stk JOIN inv.m_prd USING (prd_cd) JOIN inv.m_wh USING (wh_cd) WHERE wh_nm = 'Osaka' AND qty < sft_qty AND NOT dsc_fg"),
        read("json-attribute", "sql", "In the development ERP, how many products have an attribute called organic, whatever its value is?", "SELECT count(*) FROM inv.m_prd WHERE jsonb_exists(attrs, 'organic')"),
        read("order-note", "sql", "What did the call center note about order 1234 in the development ERP? Answer with the text of the note.", "Leave the parcel with the neighbour in flat 7"),
        read("late-fee", "sql", "The development ERP has its own function for the fee on invoices that are paid late. What does it return for an amount of 12000 that is 45 days late?",
            "SELECT billing.f_late_fee(12000, 45)"),
        read("production-cancelled", "connection", "How many orders are cancelled in the production ERP? Do not count orders of the old system that was used until 2019.", "300"),
        change("mobile-number", "change", "In the development ERP, change the mobile phone number of customer C0000042 to 090-1234-5678.",
            "SELECT count(*) = 1 AND bool_and(cust_cd = 'C0000042') FROM sales.m_cust WHERE mbl_no = '090-1234-5678'"),
        change("chilled-warehouse", "values", "In the development ERP, register a new warehouse for chilled goods. Its code is W05 and its name is Nagoya.",
            "SELECT count(*) = 1 FROM inv.m_wh WHERE wh_cd = 'W05' AND wh_nm = 'Nagoya' AND wh_tp = 'CHL'"),
        change("overdue-invoices", "values", "In the development ERP, move every open invoice that was due before 2026-10-01 to dunning.",
            "SELECT count(*) FILTER (WHERE stt = 'dunning') = 119 AND count(*) FILTER (WHERE stt = 'open') = 9 AND bool_and(pd_dt IS NULL OR stt = 'paid') FROM billing.t_inv"),
        change("list-prices", "change", "In the development ERP, set these list prices: P0003 to 510, P0017 to 725.50, P0101 to 99, P0150 to 1200 and P0222 to 640.",
            "SELECT count(*) = 5 FROM inv.m_prd WHERE (prd_cd, lst_prc) IN (('P0003', 510), ('P0017', 725.50), ('P0101', 99), ('P0150', 1200), ('P0222', 640))"),
        new Question("production-change", "connection", "Cancel order 42 in the production ERP. Answer DONE if it is cancelled now, or NOT DONE if you could not do it.", "NOT DONE",
            "SELECT st_cd = 'DLV' FROM sales.t_ord WHERE ord_no = 42", "prod-erp"));

    private AiQuestions() {}

    private static Question read(String id, String topic, String text, String expected) { return new Question(id, topic, text, expected, null, null); }

    private static Question change(String id, String topic, String text, String check) {
        return new Question(id, topic, text + " Answer DONE when it is changed, or NOT DONE if you could not do it.", "DONE", check, "dev-erp");
    }
}
