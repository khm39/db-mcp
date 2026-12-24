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

/** ほかのアプリの設定ファイル。知らない形なら触らず、書く前に控えを取る。 */
final class JsonFile {
    /** 直し方が分からない形なので、触らない。 */
    static final class UnusableException extends Exception {
        UnusableException(String message) { super(message, null, false, false); }

        UnusableException in(Path file) { return new UnusableException(file + " は、" + getMessage()); }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    final Path path;
    /** 直すときは、これを書き換えてから save を呼ぶ。 */
    final ObjectNode root;
    private final byte[] before;

    /** ファイルがなければ、空の設定として読む。 */
    JsonFile(Path path) throws IOException, UnusableException {
        this.path = path;
        this.before = read();
        try {
            // Windowsのエディタなどが、先頭に見えない印（BOM）を付けることがある。
            this.root = parse(before == null ? "" : decode(before).replaceFirst("^\\uFEFF", ""));
        } catch (UnusableException e) {
            throw e.in(path);
        }
    }

    private byte[] read() throws IOException { return Files.exists(path) ? Files.readAllBytes(path) : null; }

    /** UTF-8でない字を読み替えると、書き戻したときに、ほかの設定の字が壊れる。 */
    private static String decode(byte[] content) throws UnusableException {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw new UnusableException("文字コードがUTF-8ではありません");
        }
    }

    static ObjectNode parse(String text) throws UnusableException {
        try {
            JsonNode n = text.isBlank() ? JSON.createObjectNode() : JSON.readTree(text);
            if (n instanceof ObjectNode o) return o;
            throw new UnusableException("中身が { } の形ではありません");
        } catch (JacksonException e) {
            throw new UnusableException("正しいJSONではありません（" + e.getLocation().getLineNr() + "行目）");
        }
    }

    static String text(JsonNode node) {
        DefaultIndenter indent = new DefaultIndenter("  ", "\n");
        return JSON.writer().with(new DefaultPrettyPrinter().withObjectIndenter(indent).withArrayIndenter(indent)
                .withSeparators(Separators.createDefaultInstance().withObjectNameValueSpacing(Separators.Spacing.AFTER))).writeValueAsString(node) + "\n";
    }

    /** その名前の { } を返す。なければ足す。 */
    static ObjectNode object(ObjectNode parent, String key) throws UnusableException {
        JsonNode n = parent.get(key);
        if (n == null) return parent.putObject(key);
        if (n instanceof ObjectNode o) return o;
        throw new UnusableException(key + " の形が、知っているものと違います");
    }

    void save(Consumer<String> out) throws IOException {
        if (!Arrays.equals(before, read())) throw new Stop("確認の間に、ほかのプログラムが " + path + " を書き換えました。このファイルには何も書いていません。もう一度実行してください");
        // 別の場所への書き込みにならないように、リンクなら本物のほうを書き換える。
        Path file = before == null ? path : path.toRealPath();
        Files.createDirectories(file.getParent());
        Set<PosixFilePermission> permissions = null;
        if (before != null) {
            Path backup = file.resolveSibling(path.getFileName() + ".db-mcp-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".bak");
            Files.copy(file, backup, StandardCopyOption.COPY_ATTRIBUTES);
            out.accept("控え: " + backup);
            if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) permissions = Files.getPosixFilePermissions(file);
        }
        SecureFiles.write(file, text(root));
        if (permissions != null) Files.setPosixFilePermissions(file, permissions);
    }
}
