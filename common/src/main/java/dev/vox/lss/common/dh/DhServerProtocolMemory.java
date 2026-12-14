package dev.vox.lss.common.dh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which modern official DH protocol (16 or 17) each server last answered in, kept beside
 * the receipts and keyed by the same address hash.
 *
 * <p>It exists because an official DH server gives a player one chance per connection: on
 * the first message in another protocol it replies "Incompatible protocol version" in its
 * own, closes that player's DH session, and ignores everything after
 * ({@code ServerPlayerState}, read in the 3.4.1 jar). The reply names the server's
 * protocol, so the next join can open in it; this is where that is kept in between.
 *
 * <p>Best effort in both directions: a file that cannot be read is "unknown", and a write
 * that fails costs one more rejoin, nothing else.
 */
public final class DhServerProtocolMemory {
    public static final String DIRECTORY = "!dh-protocol-v1";
    private static final String SUFFIX = ".txt";
    static final int MAX_SERVERS = 256;
    private static final Map<Path, DhProfile> SEEN = new ConcurrentHashMap<>();
    /** The files this run of the game has written, so that each is refreshed once a run. */
    private static final java.util.Set<Path> WRITTEN = ConcurrentHashMap.newKeySet();
    private DhServerProtocolMemory() {}

    private static Path file(Path cacheRoot, String address) {
        return cacheRoot.resolve(DIRECTORY).resolve(DhReceiptStore.addressHash(address) + SUFFIX).toAbsolutePath().normalize();
    }

    /** The protocol this server last answered in, or null when nothing is known. */
    public static DhProfile known(Path cacheRoot, String address) {
        if (cacheRoot == null || address == null) return null;
        Path file = file(cacheRoot, address);
        DhProfile seen = SEEN.get(file);
        if (seen != null) return seen;
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 8) return null;
            DhProfile read = DhProfile.modernOfficial(Integer.parseInt(Files.readString(file, StandardCharsets.US_ASCII).trim()));
            if (read == null) return null;
            // An answer learned while this file was being read is newer than the file.
            DhProfile raced = SEEN.putIfAbsent(file, read);
            return raced != null ? raced : read;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** Record the protocol a server answered in. Anything but a modern official profile is ignored. */
    public static void remember(Path cacheRoot, String address, DhProfile profile) {
        if (cacheRoot == null || address == null || profile == null || !profile.modernOfficial()) return;
        Path file = file(cacheRoot, address);
        boolean unchanged = SEEN.put(file, profile) == profile;
        // An unchanged answer is still written once in each run of the game: the file's time
        // is then when the server was last used, not when it was first met, and that is the
        // order the limit below drops servers in.
        if (!WRITTEN.add(file) && unchanged) return;
        try {
            Path directory = file.getParent();
            Files.createDirectories(directory);
            // As for receipts: a temporary file of its own name (nothing planted at a known
            // name is written through), and never over something that is not a plain file.
            Path temporary = Files.createTempFile(directory, ".protocol-", ".tmp");
            try {
                Files.writeString(temporary, Integer.toString(profile.version()), StandardCharsets.US_ASCII);
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Unsafe DH protocol file");
                }
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
            prune(directory);
        } catch (IOException | RuntimeException unwritable) {
            // Remembered for this run of the game; the next run asks the server once more.
        }
    }

    /** One small file per server address ever answered; a LAN host is a new address at every port. Keep the ones used last. */
    private static void prune(Path directory) throws IOException {
        // A game that died between creating a temporary file and moving it left the file
        // behind, under a name nothing reuses. Anything of that kind older than a minute
        // belongs to no write that is still under way.
        long stale = System.currentTimeMillis() - 60_000L;
        try (var listing = Files.list(directory)) {
            for (Path p : (Iterable<Path>) listing::iterator) {
                String name = p.getFileName().toString();
                if (name.startsWith(".protocol-") && name.endsWith(".tmp") && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                        && Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis() < stale) {
                    Files.deleteIfExists(p);
                }
            }
        }
        java.util.List<Path> files;
        try (var listing = Files.list(directory)) {
            files = listing.filter(p -> p.getFileName().toString().endsWith(SUFFIX)
                    && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).collect(java.util.stream.Collectors.toList());
        }
        if (files.size() <= MAX_SERVERS) return;
        files.sort(java.util.Comparator.comparingLong(p -> {
            try { return Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis(); }
            catch (IOException e) { return 0L; }
        }));
        for (Path old : files.subList(0, files.size() - MAX_SERVERS)) {
            Files.deleteIfExists(old);
            SEEN.remove(old.toAbsolutePath().normalize());
            WRITTEN.remove(old.toAbsolutePath().normalize());
        }
    }

    /** Tests only: forget what this process has seen, so the files are what counts. */
    static void forgetSeen() { SEEN.clear(); WRITTEN.clear(); }
}
