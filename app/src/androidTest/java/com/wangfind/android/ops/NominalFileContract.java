package com.wangfind.android.ops;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Ordinary file operations in one new cache directory. No recursive cleanup. */
final class NominalFileContract implements AutoCloseable {
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private static final byte[] BODY = "synthetic file bytes".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SENTINEL = "existing sentinel".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PREFIX = Arrays.copyOf(BODY, 5);

    private static final class Claim {
        final Object key;
        final byte[] bytes;

        Claim(Object key, byte[] bytes) {
            this.key = key;
            this.bytes = bytes;
        }
    }

    private final Path root;
    private final Object rootKey;
    private final Map<Path, Claim> claims = new LinkedHashMap<>();

    private NominalFileContract(File cache) throws IOException {
        Path parent = cache.toPath().toRealPath();
        require(Files.isDirectory(parent, NOFOLLOW), "cache directory");
        root = parent.resolve("wf-nominal-" + UUID.randomUUID());
        require(Files.notExists(root, NOFOLLOW), "fresh directory");
        Files.createDirectory(root);
        rootKey = identity(root, true);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static Object identity(Path path, boolean directory) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
        require(directory ? attrs.isDirectory() : attrs.isRegularFile(), "object type");
        require(attrs.fileKey() != null, "object identity unavailable");
        return attrs.fileKey();
    }

    private void checkRoot() throws IOException {
        require(rootKey.equals(identity(root, true)), "cache test directory changed");
    }

    private void verify(Path path) throws IOException {
        checkRoot();
        Claim expected = claims.get(path);
        require(expected != null && expected.key.equals(identity(path, false)), "same regular file");
        ByteBuffer read = ByteBuffer.allocate(expected.bytes.length + 1);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, NOFOLLOW)) {
            while (read.hasRemaining()) {
                int n = channel.read(read);
                if (n < 0) break;
                require(n > 0, "read made progress");
            }
        }
        require(expected.key.equals(identity(path, false)), "read retained object");
        require(read.position() == expected.bytes.length &&
            Arrays.equals(expected.bytes, Arrays.copyOf(read.array(), read.position())), "exact bytes");
    }

    private Path create(String name, byte[] bytes) throws IOException {
        checkRoot();
        Path path = root.resolve(name);
        require(Files.notExists(path, NOFOLLOW), "fresh regular file");
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, NOFOLLOW)) {
            claims.put(path, new Claim(identity(path, false), bytes));
            ByteBuffer output = ByteBuffer.wrap(bytes);
            while (output.hasRemaining()) require(channel.write(output) > 0, "write made progress");
            channel.force(true);
        }
        verify(path);
        return path;
    }

    private void occupied(Path file) throws IOException {
        verify(file);
        try (FileChannel ignored = FileChannel.open(file, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, NOFOLLOW)) {
            throw new AssertionError("existing name accepted");
        } catch (FileAlreadyExistsException conflict) {
            verify(file);
        }
    }

    private String linkCheck(Path source, Path existing) throws IOException {
        checkRoot();
        Path link = root.resolve("link");
        require(Files.notExists(link, NOFOLLOW), "fresh link name");
        try {
            Files.createLink(link, source);
        } catch (UnsupportedOperationException | IOException unavailable) {
            // Some file systems cannot create hard links. Ambiguous outcomes must fail.
            try {
                Files.readAttributes(link, BasicFileAttributes.class, NOFOLLOW);
                throw new AssertionError("unexpected link after failed creation");
            } catch (NoSuchFileException absent) {
                verify(source);
                verify(existing);
                return "unavailable_" + unavailable.getClass().getSimpleName();
            }
        }
        claims.put(link, claims.get(source));
        verify(link);
        try {
            Files.createLink(existing, source);
            throw new AssertionError("existing link target accepted");
        } catch (FileAlreadyExistsException conflict) {
            verify(existing);
        }
        remove(link);
        claims.remove(link);
        verify(source);
        return "created_and_conflict";
    }

    private String exercise() throws IOException {
        Path source = create("source", BODY);
        Path existing = create("existing", SENTINEL);
        occupied(existing);
        Path alternate = create("alternate", BODY);
        require(!claims.get(source).key.equals(claims.get(alternate).key), "independent copy");
        occupied(alternate);
        // Closing after a prefix leaves a visible, occupied file. This is not publication.
        occupied(create("partial", PREFIX));
        verify(source);
        return linkCheck(source, existing);
    }

    private void remove(Path path) throws IOException {
        verify(path);
        Files.delete(path);
    }

    @Override public void close() throws IOException {
        for (Path file : claims.keySet()) remove(file);
        checkRoot();
        Files.delete(root);
        require(Files.notExists(root, NOFOLLOW), "test directory still present");
    }

    static String run(File ownCache) throws IOException {
        String link;
        try (NominalFileContract fixture = new NominalFileContract(ownCache)) {
            link = fixture.exercise();
        }
        return "fresh=1 create_new=1 conflict=1 visible_prefix=1 source_preserved=1 link=" +
            link + " cleanup=1";
    }
}
