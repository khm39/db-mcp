package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.core.config.Home;

/** The entry point of the program. */
public final class Main {
    static final String VERSION = "0.3.1";

    private Main() {}

    public static void main(String[] args) {
        int exit = Cli.commandLine(new Context(Home.standard())).execute(args);
        System.out.flush();
        System.exit(exit);
    }
}
