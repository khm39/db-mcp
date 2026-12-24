package com.kuraft.dbmcp.core.config;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Files and folders that only the user can read. */
public final class SecureFiles {
    private SecureFiles() {}

    public static void createDirectory(Path p) throws IOException {
        Files.createDirectories(p);
        restrict(p, true);
    }

    /** Writes under another name and then swaps, so that a stop halfway does no damage. */
    public static void write(Path target, byte[] content) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), "." + target.getFileName(), ".tmp");
        try {
            restrict(temp, false);
            Files.write(temp, content);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public static void write(Path target, String content) throws IOException {
        write(target, content.getBytes(StandardCharsets.UTF_8));
    }

    public static void restrict(Path p, boolean directory) throws IOException {
        if (Files.getFileAttributeView(p, PosixFileAttributeView.class) != null) {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(p, AclFileAttributeView.class);
        if (acl == null) return;
        AclEntry.Builder owner = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.getOwner())
                .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (directory) owner.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        acl.setAcl(List.of(owner.build()));
    }

    /** Whether nobody but the user can read it. */
    public static boolean isPrivate(Path p) throws IOException {
        if (Files.getFileAttributeView(p, PosixFileAttributeView.class) != null) {
            Set<PosixFilePermission> all = Files.getPosixFilePermissions(p);
            return all.stream().noneMatch(x -> x.name().startsWith("GROUP_") || x.name().startsWith("OTHERS_"));
        }
        AclFileAttributeView acl = Files.getFileAttributeView(p, AclFileAttributeView.class);
        if (acl == null) return true;
        UserPrincipal owner = acl.getOwner();
        for (AclEntry e : acl.getAcl())
            if (e.type() == AclEntryType.ALLOW && !e.principal().equals(owner) && e.permissions().contains(AclEntryPermission.READ_DATA)
                    && !e.principal().getName().matches("(?i)(.*\\\\)?(SYSTEM|Administrators)"))
                return false;
        return true;
    }

    public interface Locked<T> { T run() throws IOException; }

    /** Takes turns writing with other DB MCP processes that run at the same time. */
    public static <T> T locked(Path lockFile, Locked<T> work) throws IOException {
        synchronized (SecureFiles.class) {
            try (FileChannel c = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = c.lock()) {
                return work.run();
            }
        }
    }
}
