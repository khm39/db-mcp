package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.JsonFile.UnusableException;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/** DB MCP を登録できるアプリ。 */
interface App {
    /** 画面に出す名前。 */
    String label();

    /** このPCで使っていそうか。 */
    boolean present();

    Registration registration() throws IOException, UnusableException;

    /** OTHER は、同じ名前で別のサーバーが登録されている。 */
    enum Registration { MISSING, OK, OTHER }

    /** 登録に足りないもの。調べるだけで、apply を呼ぶまで何も書かない。 */
    Plan install() throws IOException, UnusableException;

    /** 外すもの。 */
    Plan remove() throws IOException, UnusableException;

    /** 登録はできていても、知っておくべきこと。 */
    List<String> advice() throws IOException;

    /** 人に見せる変更点と、それを行う処理。変更点がなければ、することもない。 */
    record Plan(List<String> steps, Work work) {
        interface Work { void run(Consumer<String> out) throws IOException; }

        boolean empty() { return steps.isEmpty(); }

        void apply(Consumer<String> out) throws IOException { if (!empty()) work.run(out); }
    }
}
