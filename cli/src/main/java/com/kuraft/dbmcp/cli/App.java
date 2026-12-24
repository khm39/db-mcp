package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.JsonFile.UnusableException;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/** An app that DB MCP can be registered with. */
interface App {
    /** The name to show on the screen. */
    String label();

    /** Whether this PC seems to use it. */
    boolean present();

    Registration registration() throws IOException, UnusableException;

    /** OTHER means that another server is registered under the same name. */
    enum Registration { MISSING, OK, OTHER }

    /** What is missing for the registration. Only checks, and writes nothing until apply is called. */
    Plan install() throws IOException, UnusableException;

    /** What to remove. */
    Plan remove() throws IOException, UnusableException;

    /** What the user should know even if the registration is complete. */
    List<String> advice() throws IOException;

    /** The changes to show to the user, and the work that makes them. If there are no changes, there is nothing to do. */
    record Plan(List<String> steps, Work work) {
        interface Work { void run(Consumer<String> out) throws IOException; }

        boolean empty() { return steps.isEmpty(); }

        void apply(Consumer<String> out) throws IOException { if (!empty()) work.run(out); }
    }
}
