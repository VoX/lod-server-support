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
}
