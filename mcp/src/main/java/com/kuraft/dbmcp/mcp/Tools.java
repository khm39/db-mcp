package com.kuraft.dbmcp.mcp;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.service.Caller;
import com.kuraft.dbmcp.core.service.Service;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** AIに見せる14個のツールの、名前、説明、入力。 */
final class Tools {
    interface Call { Map<String, Object> run(Service s, Caller c, Args a) throws DbmcpException; }

    record Definition(String name, String title, String description, Map<String, Object> properties, List<String> required, Call call) {
        /** データを変えうるツール。下見も、いったん実行してから取り消す。 */
        boolean writes() { return name.endsWith("_change"); }

        Map<String, Object> schema() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "object");
            m.put("properties", properties);
            m.put("required", required);
            m.put("additionalProperties", false);
            return m;
        }
    }

    private static final Map<String, Object> CONNECTION = text("接続先の名前。list_database_connections が返す connectionId をそのまま渡す。例: dev-orders");
    private static final Map<String, Object> DATABASE = text("データベース名。省くと、つないでいるデータベース。DBのファイルを直接開くSQLiteやH2では要らない。例: shop");
    private static final Map<String, Object> SCHEMA = text("スキーマ名。省くと全スキーマが対象。例: public");
    private static final Map<String, Object> OFFSET = integer("続きを読む位置。前の結果の nextOffset をそのまま渡す。初めは省く", 0, null);
    private static final Map<String, Object> ROWS = integer("返す行数の上限。省くと接続先の設定（初期値は100）。例: 20", 1, 1000);

    private static final Map<String, Object> CHANGE = text("変更のSQLを1文。値は ? と書いてパラメータで渡す。例: UPDATE orders SET status = ? WHERE id = ?");

    private Tools() {}

    static final List<Definition> ALL = List.of(
        new Definition("list_database_connections", "接続先の一覧",
            "利用者が登録したDBの接続先を一覧にする。DBを使う作業では最初に呼び、返ってきた connectionId をほかのツールに渡す。"
            + "環境（開発、検証、本番）、操作の種類ごとの権限（allow、ask、deny）、書き込めるか（canWrite）、使えないときの理由も分かる。"
            + "接続先の追加や権限の変更はできない。必要なら、利用者に端末での操作を頼む。",
            Map.of(), List.of(), (s, c, a) -> s.listConnections()),
        new Definition("test_database_connection", "接続の確認",
            "接続先につながるかを確かめる。製品と版、読み取り用アカウントで書き込めないと確かめられたか、名前を囲む引用符、"
            + "引用符のない名前の大文字と小文字の扱いも返す。SQLを書く前に製品や引用符を知りたいときや、接続の失敗を調べるときに使う。"
            + "決まった検査だけを行い、表の中身は読まない。",
            props("connectionId", CONNECTION), List.of("connectionId"), (s, c, a) -> s.testConnection(c, a.required("connectionId"))),
        new Definition("list_database_schemas", "スキーマの一覧",
            "接続先にあるスキーマとデータベースの名前を一覧にする。表を探す前に、どのスキーマがあるかを知りたいときに使う。"
            + "isDefault は、スキーマ名を付けずに書いたときに使われるもの。isSystem は製品が自分で使うもの。"
            + "表の名前の一部が分かっているなら、search_database_objects のほうが早い。",
            props("connectionId", CONNECTION), List.of("connectionId"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "スキーマの一覧", request("schemas"))),
        new Definition("list_schema_object_kinds", "種類の一覧",
            "接続先で使える、オブジェクトの種類（TABLE、VIEW、FUNCTION、PROCEDUREなど）を一覧にする。"
            + "種類の名前は製品によって違うので、list_schema_objects の kind に何を渡せるか分からないときに使う。"
            + "表やビューだけを見たいなら、呼ばなくてよい。",
            props("connectionId", CONNECTION), List.of("connectionId"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "種類の一覧", request("kinds"))),
        new Definition("list_schema_objects", "表などの一覧",
            "スキーマにある表、ビュー、関数、プロシージャの名前とコメントを、最大200件返す。スキーマの全体を見渡すときに使う。"
            + "続きがあれば nextOffset が返るので、offset に渡して呼び直す。索引や連番などは、kind を指定したときだけ返る。"
            + "列は返さない。列を知りたいときは get_database_object_description を、名前で探すときは search_database_objects を使う。",
            props("connectionId", CONNECTION, "databaseName", DATABASE, "schemaName", SCHEMA,
                "kind", text("種類。省くと表、ビュー、関数、プロシージャ。例: TABLE"), "offset", OFFSET), List.of("connectionId"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "一覧: " + place(a, a.text("kind")), located(a, "objects"))),
        new Definition("get_database_object_description", "表や関数の説明",
            "1つの表やビューの、列、型、主キー、外部キー、この表を参照している表、索引、コメントを返す。SQLを書く前に、列の名前と型を確かめるために使う。"
            + "kind に FUNCTION か PROCEDURE を渡すと、引数と戻り値の型を返す。同じ名前の関数が複数あれば、すべて返す。"
            + "製品から取れなかった項目は unavailable に並ぶ。空とは意味が違うので注意する。表の中身は返さない。",
            props("connectionId", CONNECTION, "databaseName", DATABASE, "schemaName", SCHEMA,
                "kind", text("種類。表とビューなら省ける。関数は FUNCTION、プロシージャは PROCEDURE"),
                "objectName", text("表や関数の名前。スキーマ名は付けず、引用符でも囲まない。例: orders")), List.of("connectionId", "objectName"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "説明: " + place(a, a.required("objectName")), located(a, "describe"))),
        new Definition("preview_table_data", "表の先頭の行",
            "表やビューの先頭の行を、SQLを書かずに読む。どんな値が入っているかをざっと見たいときに使う。並び順は決まっていない。"
            + "条件、並べ替え、集計、結合が要るときは execute_sql_query を使う。"
            + "行が残っていれば resultSetId と nextOffset が返るので、fetch_query_result で続きを読める。",
            props("connectionId", CONNECTION, "databaseName", DATABASE, "schemaName", SCHEMA,
                "tableName", text("表かビューの名前。スキーマ名は付けず、引用符でも囲まない。例: orders"), "maxRowCount", ROWS), List.of("connectionId", "tableName"),
            (s, c, a) -> s.preview(c, a.required("connectionId"), a.text("databaseName"), a.text("schemaName"), a.required("tableName"), a.integer("maxRowCount"))),
        new Definition("execute_sql_query", "読み取りのSQLを実行",
            "読み取りのSQL（SELECT、WITH、SHOW、EXPLAINなど）を1文だけ実行し、列と行を返す。データや表定義を変えるときは execute_sql_change を使う。EXPLAIN ANALYZE は使えない。"
            + "値はSQLに直接書かず、? と書いて queryParameters で渡す。例: queryText が SELECT id FROM orders WHERE status = ? で、queryParameters が [\"paid\"]。"
            + "件数が多い表では、条件や集計で絞る。行が残っていれば resultSetId と nextOffset が返るので、fetch_query_result で続きを読む。"
            + "update のような単語を列の名前に使うときは、引用符で囲む。PostgreSQLのJSONBの ? 演算子は ?? と書く。"
            + "桁の多い数値は文字列で、バイナリは大きさだけで返る。",
            props("connectionId", CONNECTION, "queryText", text("SQLを1文。例: SELECT status, count(*) FROM orders GROUP BY status"),
                "queryParameters", parameters(), "maxRowCount", ROWS), List.of("connectionId", "queryText"),
            (s, c, a) -> s.query(c, a.required("connectionId"), a.required("queryText"), a.list("queryParameters"), a.integer("maxRowCount"))),
        new Definition("preview_sql_change", "変更の下見",
            "データや表定義を変えるSQLを1文だけ実行し、すぐに取り消して、変わる行数を返す。データは変わらない。execute_sql_change の前に、条件が正しいかを確かめるために使う。"
            + "UPDATEとDELETEでは、変わる行の一部を、変更前の値で sampleRows に返す。変えたい行だけが含まれているかを、必ず見て確かめる。"
            + "トリガーや外部キーの連動で、ほかの行も変わるときは otherChangedRowCount に、DROPとTRUNCATEで消える行は removedRowCount に出る。"
            + "実行する間は行や表がロックされ、連番は進んだまま戻らない。取り消せると確かめられない変更（H2のCREATEやTRUNCATEなど）では使えない。",
            props("connectionId", CONNECTION, "queryText", CHANGE, "queryParameters", parameters(), "queryParameterSets", parameterSets()),
            List.of("connectionId", "queryText"), (s, c, a) -> s.previewChange(c, a.required("connectionId"), a.required("queryText"), a.sets())),
        new Definition("execute_sql_change", "変更のSQLを実行",
            "データを変えるSQL（INSERT、UPDATE、DELETE、MERGE、TRUNCATE）か、表定義を変えるSQL（CREATE、ALTER、DROP）を1文だけ実行し、確定する。"
            + "データの変更では、変わるはずの行数を expectedRowCount に必ず入れる。実際の行数と違うか、上限を超えると、確定せずに取り消してエラーを返す。"
            + "違ったときは、行数だけを変えてやり直すことはできない。preview_sql_change で、変わる行が意図したものかを先に確かめる。"
            + "同じSQLを値だけ変えて繰り返すときは queryParameterSets にまとめると、全部が成功したときだけ確定する。"
            + "INSERTでは、DBが自動で付けた番号が generatedKeys に入る。RETURNING も使える（PostgreSQLとSQLite）。"
            + "権限が ask の接続先では、利用者に確認のフォームが出る。BEGINやCOMMIT、GRANT、プロシージャの呼び出しはできない。"
            + "OUTCOME_UNKNOWN が返ったら、やり直す前に今の値を確かめる。",
            props("connectionId", CONNECTION, "queryText", CHANGE, "queryParameters", parameters(), "queryParameterSets", parameterSets(),
                "expectedRowCount", integer("変わるはずの行数。queryParameterSets を使うときは合計。連動して変わる行は含めない。表定義の変更とTRUNCATEでは省く。例: 1", 0, null),
                "reason", text("何のための変更か。利用者の確認と記録に使う。例: 注文42の状態を支払い済みに直す")),
            List.of("connectionId", "queryText", "reason"),
            (s, c, a) -> s.change(c, a.required("connectionId"), a.required("queryText"), a.sets(), a.required("reason"), a.count("expectedRowCount"))),
        new Definition("fetch_query_result", "結果の続き",
            "execute_sql_query か preview_table_data の結果の、続きの行を返す。SQLは流し直さず、最初に取っておいた結果（最大1,000行、10分間）から返すので、途中でデータが変わってもずれない。"
            + "前の結果の resultSetId と nextOffset を渡す。nextOffset が返らなくなったら終わり。"
            + "RESULT_EXPIRED になったら、必要に応じてSQLを実行し直す。",
            props("resultSetId", text("結果の番号。例: r-17"), "offset", integer("読み始める行。前の結果の nextOffset をそのまま渡す。例: 100", 0, null)),
            List.of("resultSetId", "offset"), (s, c, a) -> s.fetch(c, a.required("resultSetId"), a.offset())),
        new Definition("list_recent_sql_queries", "実行中と最近のSQL",
            "この会話のサーバーから実行した、実行中と最近のSQLを、新しい順に最大50件返す。状態、所要時間、行数と、止めるときに使う sessionId が分かる。"
            + "長くかかっているSQLを調べるときや、前に実行したSQLを見直すときに使う。ほかのプログラムやほかの利用者のSQLは出ない。",
            props("connectionId", CONNECTION), List.of("connectionId"), (s, c, a) -> s.recentQueries(a.required("connectionId"))),
        new Definition("cancel_sql_query", "SQLを止める",
            "実行中のSQLを止める。list_recent_sql_queries が返す sessionId を渡す。sessionId は実行中のSQLの番号で、Claude Codeの会話の番号ではない。"
            + "このサーバーから実行したSQLだけを止められる。すでに終わっていれば stopped は false になる。",
            props("sessionId", text("止めるSQLの番号。例: q-3")), List.of("sessionId"), (s, c, a) -> s.cancel(c, a.required("sessionId"))),
        new Definition("search_database_objects", "名前で探す",
            "すべてのスキーマから、表、ビュー、列、関数、プロシージャを名前で探し、最大200件返す。「顧客のメールアドレスはどの表にあるか」のように、場所が分からないときに使う。"
            + "大文字と小文字は区別しない。名前の一部を渡せば、それを含むものが見つかる。* を使うと名前の全体と比べる（例: order_*）。"
            + "コメントや表の中身は探さない。製品が自分で使うスキーマは、schemaName で指定したときだけ探す。",
            props("connectionId", CONNECTION, "namePattern", text("探す名前。例: email、order_*"), "databaseName", DATABASE, "schemaName", SCHEMA,
                "kind", text("種類。省くとすべて。列だけなら COLUMN、表だけなら TABLE"), "offset", OFFSET), List.of("connectionId", "namePattern"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "検索: " + a.required("namePattern"), located(a, "search"))));

    private static Map<String, Object> request(String what) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("what", what);
        return m;
    }

    private static Map<String, Object> located(Args a, String what) throws DbmcpException {
        Map<String, Object> m = request(what);
        m.put("databaseName", a.text("databaseName"));
        m.put("schemaName", a.text("schemaName"));
        m.put("kind", a.text("kind"));
        m.put("objectName", a.text("objectName"));
        m.put("namePattern", a.text("namePattern"));
        m.put("offset", a.offset());
        return m;
    }

    private static String place(Args a, String name) throws DbmcpException {
        List<String> parts = new ArrayList<>();
        for (String p : new String[] {a.text("databaseName"), a.text("schemaName"), name}) if (p != null) parts.add(p);
        return parts.isEmpty() ? "すべて" : String.join(".", parts);
    }

    private static Map<String, Object> text(String description) { return Map.of("type", "string", "description", description); }

    private static Map<String, Object> integer(String description, Integer min, Integer max) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "integer");
        m.put("description", description);
        if (min != null) m.put("minimum", min);
        if (max != null) m.put("maximum", max);
        return m;
    }

    private static Map<String, Object> parameters() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "array");
        m.put("description", "? に入れる値を、出てくる順に並べる。文字列、数値、真偽値、null はそのまま書く。日付など型の区別が要る値は "
                + "{\"type\": \"timestamp\", \"value\": \"2026-12-01T00:00:00\"} と書く。使える型は string、integer、decimal、boolean、date、time、timestamp、timestamptz、uuid、binary（Base64）");
        m.put("items", Map.of());
        return m;
    }

    private static Map<String, Object> parameterSets() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "array");
        m.put("description", "同じSQLを繰り返すときの、パラメータの組の並び（1,000組まで）。queryParameters とは一緒に使わない。例: [[\"paid\", 1], [\"paid\", 2]]");
        m.put("items", Map.of("type", "array", "items", Map.of()));
        return m;
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
