package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.config.SecureFiles;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Set;
import java.util.function.Consumer;
import tools.jackson.core.JacksonException;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.core.util.Separators;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Another app's settings file. Leaves forms it does not know alone, and makes a copy before writing. */
final class JsonFile {
    /** The file has a form that DB MCP does not know how to change, so it is left alone. */
    static final class UnusableException extends Exception {
        UnusableException(String message) { super(message, null, false, false); }

        UnusableException in(Path file) { return new UnusableException(file + ": " + getMessage()); }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    final Path path;
    /** To change the file, modify this and then call save. */
    final ObjectNode root;
    private final byte[] before;

    /** If the file does not exist, reads it as empty settings. */
    JsonFile(Path path) throws IOException, UnusableException {
        this.path = path;
        this.before = read();
        try {
            // Editors on Windows and other programs sometimes add an invisible mark (BOM) at the start.
            this.root = parse(before == null ? "" : decode(before).replaceFirst("^\\uFEFF", ""));
        } catch (UnusableException e) {
            throw e.in(path);
        }
    }

    private byte[] read() throws IOException { return Files.exists(path) ? Files.readAllBytes(path) : null; }

    /** Replacing characters that are not UTF-8 would damage other settings when the file is written back. */
    private static String decode(byte[] content) throws UnusableException {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw new UnusableException("The file is not encoded in UTF-8");
        }
    }

    static ObjectNode parse(String text) throws UnusableException {
        try {
            JsonNode n = text.isBlank() ? JSON.createObjectNode() : JSON.readTree(text);
            if (n instanceof ObjectNode o) return o;
            throw new UnusableException("The content is not in the form { }");
        } catch (JacksonException e) {
            throw new UnusableException("This is not valid JSON (line " + e.getLocation().getLineNr() + ")");
        }
    }

    static String text(JsonNode node) {
        DefaultIndenter indent = new DefaultIndenter("  ", "\n");
        return JSON.writer().with(new DefaultPrettyPrinter().withObjectIndenter(indent).withArrayIndenter(indent)
                .withSeparators(Separators.createDefaultInstance().withObjectNameValueSpacing(Separators.Spacing.AFTER))).writeValueAsString(node) + "\n";
    }

    /** Returns the { } with this name. Adds it if there is none. */
    static ObjectNode object(ObjectNode parent, String key) throws UnusableException {
        JsonNode n = parent.get(key);
        if (n == null) return parent.putObject(key);
        if (n instanceof ObjectNode o) return o;
        throw new UnusableException(key + " has a form that DB MCP does not know");
    }

    void save(Consumer<String> out) throws IOException {
        if (!Arrays.equals(before, read())) throw new Stop("Another program changed " + path + " during the confirmation. Nothing was written to this file. Run the command again");
        // If this is a link, change the real file, so that nothing is written to a different place.
        Path file = before == null ? path : path.toRealPath();
        Files.createDirectories(file.getParent());
        Set<PosixFilePermission> permissions = null;
        if (before != null) {
            Path backup = file.resolveSibling(path.getFileName() + ".db-mcp-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".bak");
            Files.copy(file, backup, StandardCopyOption.COPY_ATTRIBUTES);
            out.accept("Copy: " + backup);
            if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) permissions = Files.getPosixFilePermissions(file);
        }
        SecureFiles.write(file, text(root));
        if (permissions != null) Files.setPosixFilePermissions(file, permissions);
    }
}
