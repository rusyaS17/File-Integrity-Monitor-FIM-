package kz.kaznaru.fim.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Stores a random HMAC key in a per-user directory with restrictive OS permissions. */
public final class BaselineKeyStore {

    public static final String KEY_FILE_PROPERTY = "fim.baseline-key-file";

    private static final int KEY_BYTES = 32;
    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> PRIVATE_FILE =
            PosixFilePermissions.fromString("rw-------");
    private static final Set<AclEntryPermission> OWNER_PERMISSIONS =
            EnumSet.allOf(AclEntryPermission.class);

    private final Path keyFile;
    private final SecureRandom secureRandom;

    public BaselineKeyStore(Path keyFile) {
        this(keyFile, new SecureRandom());
    }

    BaselineKeyStore(Path keyFile, SecureRandom secureRandom) {
        this.keyFile = keyFile.toAbsolutePath().normalize();
        this.secureRandom = secureRandom;
    }

    public static BaselineKeyStore forCurrentUser() {
        String configuredKeyFile = System.getProperty(KEY_FILE_PROPERTY);
        if (configuredKeyFile != null && !configuredKeyFile.isBlank()) {
            return new BaselineKeyStore(Path.of(configuredKeyFile));
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        Path directory;
        if (os.contains("win")) {
            String localAppData = System.getenv("LOCALAPPDATA");
            Path base = localAppData == null || localAppData.isBlank()
                    ? home.resolve("AppData").resolve("Local")
                    : Path.of(localAppData).toAbsolutePath().normalize();
            directory = base.resolve("FIM SENTINEL");
        } else if (os.contains("mac") || os.contains("darwin")) {
            directory = home.resolve("Library").resolve("Application Support")
                    .resolve("FIM SENTINEL");
        } else {
            String xdgConfigHome = System.getenv("XDG_CONFIG_HOME");
            Path base = xdgConfigHome == null || xdgConfigHome.isBlank()
                    ? home.resolve(".config")
                    : Path.of(xdgConfigHome).toAbsolutePath().normalize();
            directory = base.resolve("fim-sentinel");
        }
        return new BaselineKeyStore(directory.resolve("baseline-hmac.key"));
    }

    public Path keyFile() {
        return keyFile;
    }

    /** Loads an existing key. It never creates or repairs a missing or malformed key. */
    public byte[] loadKey() throws IOException {
        prepareAndValidateDirectory(false);
        if (!Files.exists(keyFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.isSymbolicLink(keyFile)
                || !Files.isRegularFile(keyFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Baseline HMAC key is not a regular protected file");
        }
        validatePermissions(keyFile, false);
        String encoded = Files.readString(keyFile, StandardCharsets.US_ASCII);
        if (encoded.endsWith("\n")) {
            encoded = encoded.substring(0, encoded.length() - 1);
        }
        if (!encoded.matches("(?i)[0-9a-f]{64}")) {
            throw new IOException("Baseline HMAC key file is malformed");
        }
        return HexFormat.of().parseHex(encoded);
    }

    /** Creates a key only for an explicit initial-baseline or legacy-migration operation. */
    public byte[] loadOrCreateKey() throws IOException {
        prepareAndValidateDirectory(true);
        byte[] existing = loadKey();
        if (existing != null) {
            return existing;
        }

        byte[] generated = new byte[KEY_BYTES];
        secureRandom.nextBytes(generated);
        byte[] encoded = (HexFormat.of().formatHex(generated) + "\n")
                .getBytes(StandardCharsets.US_ASCII);
        try {
            createKeyFile(encoded);
            validatePermissions(keyFile, false);
            return generated;
        } catch (FileAlreadyExistsException race) {
            Arrays.fill(generated, (byte) 0);
            return loadKey();
        } catch (IOException | RuntimeException failure) {
            Arrays.fill(generated, (byte) 0);
            throw failure;
        }
    }

    private void prepareAndValidateDirectory(boolean create) throws IOException {
        Path parent = keyFile.getParent();
        if (parent == null) {
            throw new IOException("Baseline HMAC key must have a parent directory");
        }
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            if (!create) {
                return;
            }
            Files.createDirectories(parent);
            secureNewDirectory(parent);
        }
        if (Files.isSymbolicLink(parent)
                || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Baseline HMAC key directory is not a protected directory");
        }
        validatePermissions(parent, true);
    }

    private void createKeyFile(byte[] encoded) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(
                keyFile.getParent(), PosixFileAttributeView.class);
        if (posix != null) {
            FileAttribute<?> attributes = PosixFilePermissions.asFileAttribute(PRIVATE_FILE);
            Files.createFile(keyFile, attributes);
        } else {
            Files.createFile(keyFile);
            try {
                setOwnerOnlyAcl(keyFile, false);
            } catch (IOException failure) {
                Files.deleteIfExists(keyFile);
                throw failure;
            }
        }
        try {
            Files.write(keyFile, encoded);
        } catch (IOException failure) {
            Files.deleteIfExists(keyFile);
            throw failure;
        }
    }

    private void secureNewDirectory(Path directory) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(
                directory, PosixFileAttributeView.class);
        if (posix != null) {
            Files.setPosixFilePermissions(directory, PRIVATE_DIRECTORY);
            return;
        }
        setOwnerOnlyAcl(directory, true);
    }

    private void validatePermissions(Path path, boolean directory) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(
                path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(
                    path, LinkOption.NOFOLLOW_LINKS);
            if (permissions.stream().anyMatch(permission ->
                    permission.name().startsWith("GROUP_")
                            || permission.name().startsWith("OTHERS_"))) {
                throw new IOException("Baseline HMAC key permissions must be owner-only");
            }
            if (!permissions.contains(PosixFilePermission.OWNER_READ)
                    || (directory && !permissions.contains(PosixFilePermission.OWNER_EXECUTE))) {
                throw new IOException("Baseline HMAC key permissions deny owner access");
            }
            return;
        }

        AclFileAttributeView acl = Files.getFileAttributeView(
                path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl == null) {
            throw new IOException("This file system cannot enforce private HMAC key permissions");
        }
        UserPrincipal owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
        List<AclEntry> entries = acl.getAcl();
        if (entries.isEmpty() || entries.stream().anyMatch(entry ->
                entry.type() != AclEntryType.ALLOW || !entry.principal().equals(owner))) {
            throw new IOException("Baseline HMAC key ACL must grant access only to its owner");
        }
        if (entries.stream().noneMatch(entry -> entry.permissions().contains(
                directory ? AclEntryPermission.LIST_DIRECTORY : AclEntryPermission.READ_DATA))) {
            throw new IOException("Baseline HMAC key ACL denies owner read access");
        }
    }

    private void setOwnerOnlyAcl(Path path, boolean directory) throws IOException {
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (acl == null) {
            throw new IOException("This file system cannot enforce private HMAC key permissions");
        }
        UserPrincipal owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
        AclEntry.Builder entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(OWNER_PERMISSIONS);
        if (directory) {
            entry.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        }
        acl.setAcl(List.of(entry.build()));
        validatePermissions(path, directory);
    }
}
