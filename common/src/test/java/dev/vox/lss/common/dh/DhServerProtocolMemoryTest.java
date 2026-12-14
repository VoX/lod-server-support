package dev.vox.lss.common.dh;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DhServerProtocolMemoryTest {
    @TempDir Path root;

    @BeforeEach void forget() { DhServerProtocolMemory.forgetSeen(); }

    @Test void nothingIsKnownAboutAServerNeverSeen() {
        assertNull(DhServerProtocolMemory.known(root, "play.example.org"));
        assertNull(DhServerProtocolMemory.known(root, null));
        assertNull(DhServerProtocolMemory.known(null, "play.example.org"));
        assertFalse(Files.exists(root.resolve(DhServerProtocolMemory.DIRECTORY)), "asking writes nothing");
    }

    @Test void whatAServerAnsweredInIsKnownAgainAfterARestartOfTheGame() throws Exception {
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.OFFICIAL_17);
        DhServerProtocolMemory.forgetSeen();            // a new process: only the file is left
        assertEquals(DhProfile.OFFICIAL_17, DhServerProtocolMemory.known(root, "play.example.org"));
        assertEquals(DhProfile.OFFICIAL_17, DhServerProtocolMemory.known(root, "PLAY.Example.org"), "the address is normalized as for receipts");
        assertNull(DhServerProtocolMemory.known(root, "other.example.org"), "one server says nothing about another");
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.OFFICIAL_16);
        DhServerProtocolMemory.forgetSeen();
        assertEquals(DhProfile.OFFICIAL_16, DhServerProtocolMemory.known(root, "play.example.org"), "a later answer replaces the earlier one");
        try (var files = Files.list(root.resolve(DhServerProtocolMemory.DIRECTORY))) {
            var names = files.map(p -> p.getFileName().toString()).toList();
            assertEquals(1, names.size(), "one file per server, no temporary file left: " + names);
            assertFalse(names.getFirst().contains("example"), "the address itself is not in the file name");
        }
    }

    @Test void onlyTheModernOfficialProtocolsAreRemembered() {
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.SUPPORT_15);
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.OFFICIAL_15);
        DhServerProtocolMemory.remember(root, "play.example.org", null);
        assertNull(DhServerProtocolMemory.known(root, "play.example.org"));
    }

    @Test void aFileThatIsNotAProtocolNumberIsUnknownNotAnError() throws Exception {
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.OFFICIAL_17);
        Path file;
        try (var files = Files.list(root.resolve(DhServerProtocolMemory.DIRECTORY))) { file = files.findFirst().orElseThrow(); }
        // The last one would read as 17 after trimming: a file is a protocol number and a line end, nothing longer.
        for (String junk : new String[]{"", "seventeen", "18", "15", "170000000000", "17" + " ".repeat(40)}) {
            Files.writeString(file, junk);
            DhServerProtocolMemory.forgetSeen();
            assertNull(DhServerProtocolMemory.known(root, "play.example.org"), "content: '" + junk + "'");
        }
        Files.delete(file);Files.createDirectory(file);
        DhServerProtocolMemory.forgetSeen();
        assertNull(DhServerProtocolMemory.known(root, "play.example.org"), "a directory in its place");
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.OFFICIAL_16);
        assertEquals(DhProfile.OFFICIAL_16, DhServerProtocolMemory.known(root, "play.example.org"),
                "a write that cannot land is still remembered for this run of the game");
    }

    @Test void onlyTheNewestServersAreKept() throws Exception {
        int extra = 5;
        for (int i = 0; i < DhServerProtocolMemory.MAX_SERVERS + extra; i++) {
            DhServerProtocolMemory.remember(root, "lan-host:" + (30000 + i), DhProfile.OFFICIAL_17);
            Path newest;
            try (var files = Files.list(root.resolve(DhServerProtocolMemory.DIRECTORY))) {
                newest = files.max(java.util.Comparator.comparing(p -> p.toFile().lastModified())).orElseThrow();
            }
            // File times can be coarser than this loop: make the order unambiguous.
            Files.setLastModifiedTime(root.resolve(DhServerProtocolMemory.DIRECTORY).resolve(
                    DhReceiptStore.addressHash("lan-host:" + (30000 + i)) + ".txt"), java.nio.file.attribute.FileTime.fromMillis(1_000_000L + i * 1000L));
        }
        try (var files = Files.list(root.resolve(DhServerProtocolMemory.DIRECTORY))) {
            assertEquals(DhServerProtocolMemory.MAX_SERVERS, files.count());
        }
        DhServerProtocolMemory.forgetSeen();
        assertNull(DhServerProtocolMemory.known(root, "lan-host:30000"), "the oldest went");
        assertEquals(DhProfile.OFFICIAL_17, DhServerProtocolMemory.known(root, "lan-host:" + (30000 + DhServerProtocolMemory.MAX_SERVERS + extra - 1)), "the newest stayed");
    }

    /** The limit drops the servers used longest ago, not the ones met first: a server joined in
     *  every run of the game keeps its place however many others come after it. */
    @Test void aServerUsedInALaterRunIsNotTheFirstToGo() throws Exception {
        Path directory = root.resolve(DhServerProtocolMemory.DIRECTORY);
        java.util.function.Function<String, Path> fileOf = address -> directory.resolve(DhReceiptStore.addressHash(address) + ".txt");
        DhServerProtocolMemory.remember(root, "home.example.org", DhProfile.OFFICIAL_17);
        Files.setLastModifiedTime(fileOf.apply("home.example.org"), java.nio.file.attribute.FileTime.fromMillis(1_000L));
        for (int i = 0; i < DhServerProtocolMemory.MAX_SERVERS - 1; i++) {
            DhServerProtocolMemory.remember(root, "lan-host:" + (30000 + i), DhProfile.OFFICIAL_17);
            Files.setLastModifiedTime(fileOf.apply("lan-host:" + (30000 + i)), java.nio.file.attribute.FileTime.fromMillis(1_000_000L + i * 1000L));
        }
        DhServerProtocolMemory.forgetSeen();            // the next run of the game
        assertEquals(DhProfile.OFFICIAL_17, DhServerProtocolMemory.known(root, "home.example.org"));
        DhServerProtocolMemory.remember(root, "home.example.org", DhProfile.OFFICIAL_17);   // it answered in 17 again
        assertTrue(Files.getLastModifiedTime(fileOf.apply("home.example.org")).toMillis() > 1_000_000_000L,
                "an unchanged answer still refreshes the file once a run");
        DhServerProtocolMemory.remember(root, "one-more.example.org", DhProfile.OFFICIAL_16);   // one over the limit
        DhServerProtocolMemory.forgetSeen();
        assertEquals(DhProfile.OFFICIAL_17, DhServerProtocolMemory.known(root, "home.example.org"), "the server in use stayed");
        assertNull(DhServerProtocolMemory.known(root, "lan-host:30000"), "the one used longest ago went");
    }

    /** Nothing planted at a known name is written through: the temporary file has a name of its
     *  own, and a link where a server's file belongs is not followed. */
    @Test void aLinkInPlaceOfAFileIsNeitherReadNorWrittenThrough() throws Exception {
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.OFFICIAL_16);
        Path file;
        try (var files = Files.list(root.resolve(DhServerProtocolMemory.DIRECTORY))) { file = files.findFirst().orElseThrow(); }
        Path victim = Files.writeString(root.resolve("victim.txt"), "17");
        Files.delete(file);
        try {
            Files.createSymbolicLink(file, victim);
            Files.createSymbolicLink(file.resolveSibling(file.getFileName() + ".tmp"), victim);   // the old temporary name
        } catch (java.io.IOException | UnsupportedOperationException noLinksHere) {
            org.junit.jupiter.api.Assumptions.abort("this file system makes no symbolic links");
        }
        DhServerProtocolMemory.forgetSeen();
        assertNull(DhServerProtocolMemory.known(root, "play.example.org"), "a link is not a remembered answer");
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.OFFICIAL_16);
        assertEquals("17", Files.readString(victim), "the file the links point at is untouched");
    }

    /** A temporary file that a dead game left behind is swept by the next write; one that is fresh
     *  may belong to a write under way and stays. */
    @Test void anOldTemporaryFileIsSweptAndAFreshOneIsLeft() throws Exception {
        DhServerProtocolMemory.remember(root, "play.example.org", DhProfile.OFFICIAL_16);
        Path directory = root.resolve(DhServerProtocolMemory.DIRECTORY);
        Path old = Files.writeString(directory.resolve(".protocol-123.tmp"), "17");
        Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 3_600_000L));
        Path fresh = Files.writeString(directory.resolve(".protocol-456.tmp"), "17");
        DhServerProtocolMemory.remember(root, "other.example.org", DhProfile.OFFICIAL_17);
        assertFalse(Files.exists(old), "left by a game that died an hour ago");
        assertTrue(Files.exists(fresh), "a minute has not passed: it may be someone's write");
    }
}
