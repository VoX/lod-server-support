package dev.vox.lss.networking.server;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C1 (review-fixes round): nothing in CI constructs the store through the real service
 * wiring, so the Environment assembly was guarded only by manual burn-in — and the
 * 6/7-arg Environment convenience ctors default {@code registryFingerprint} to "",
 * meaning DROPPING the argument compiles and silently disables the R2-M3 registry
 * guard. Source-regex (the LanHookContractTest precedent — the service classloads MC
 * types fabric-loader-junit cannot construct): the production Environment call must
 * pass the full shape with the fingerprint, and the mask snapshot must carry the B11
 * transient rung.
 */
class StoreEnvironmentContractTest {

    /** Survives both the Gradle CWD (module dir) and an IDE repo-root CWD. */
    private static Path serviceSource() {
        return dev.vox.lss.testutil.SourcePaths.mainSource(
                "dev/vox/lss/networking/server/RequestProcessingService.java");
    }

    @Test
    void environmentConstructionPassesTheRegistryFingerprint() throws Exception {
        String source = Files.readString(serviceSource());
        // The delegation is pinned AT the call site — of() in the ordered slot,
        // contentOf() in the content slot (fix-review MAJOR: with two adjacent
        // one-word-different suppliers, wiring the content slot to of() compiled,
        // passed every suite, and re-enabled the every-boot rebuild). The one-walk
        // pin below keeps both derivations on a single registry walk (plan §3.2).
        var call = Pattern.compile(
                "new dev\\.vox\\.lss\\.common\\.store\\.SqliteLodStore\\.Environment\\("
                        + "[^;]*RegistryFingerprint\\.of\\(\\s*"
                        + "registryIds\\.states\\(\\),\\s*registryIds\\.biomes\\(\\)\\)\\s*,\\s*"
                        + "[^;]*RegistryFingerprint\\.contentOf\\(\\s*"
                        + "registryIds\\.states\\(\\),\\s*registryIds\\.biomes\\(\\)\\)\\s*,",
                Pattern.DOTALL);
        assertTrue(call.matcher(source).find(),
                "the production Environment must derive the ordered fingerprint via"
                        + " RegistryFingerprint.of and the content fingerprint via"
                        + " .contentOf, both from registryIds — dropping, reordering,"
                        + " or swapping the delegations compiles and silently disables"
                        + " the registry guard / the v0.13.1 permutation tolerance"
                        + " (an empty or order-sensitive content fingerprint rebuilds"
                        + " every boot)");
        assertTrue(source.contains("var registryIds = storeRegistryIdentity(server);"),
                "both fingerprints must come from ONE registry walk (plan §3.2 — the"
                        + " ~84k-state identity walk must not run twice at boot)");
    }

    @Test
    void environmentConstructionPassesTheBuildMarkerThroughTheLoaderSeam() throws Exception {
        // paper-version-guard-store-plan §3.2: the 9-arg convenience ctor defaults the
        // build version to the RUNNING version and the legacy rule to REFRESH, so dropping
        // these arguments compiles and silently loses the marker's purpose. The jar's build
        // version comes from BuildInfo (never server.getServerVersion()), and the platform
        // name and one-shot rule from the loader seam.
        String source = Files.readString(serviceSource());
        var call = Pattern.compile(
                "new dev\\.vox\\.lss\\.common\\.store\\.SqliteLodStore\\.Environment\\("
                        + "[^;]*RegistryFingerprint\\.contentOf\\([^;]*?\\)\\s*,\\s*"
                        + "(?://[^\\n]*\\s*)*"
                        + "dev\\.vox\\.lss\\.common\\.BuildInfo\\.minecraftVersion\\(\\)\\s*,\\s*"
                        + "dev\\.vox\\.lss\\.platform\\.LoaderServices\\.get\\(\\)\\.storePlatform\\(\\)\\s*,\\s*"
                        + "dev\\.vox\\.lss\\.platform\\.LoaderServices\\.get\\(\\)\\.legacyStoreMigration\\(\\)\\s*,\\s*"
                        + "dev\\.vox\\.lss\\.common\\.BuildInfo\\.minecraftVersionRule\\(\\)\\s*\\)",
                Pattern.DOTALL);
        assertTrue(call.matcher(source).find(),
                "the production Environment must pass BuildInfo.minecraftVersion() and the"
                        + " loader seam's storePlatform()/legacyStoreMigration() and the jar's rule after the"
                        + " fingerprints");
    }

    @Test
    void maskSnapshotCarriesTheTransientProbeRung() throws Exception {
        String source = Files.readString(serviceSource());
        assertTrue(source.contains("isTerminalForActive"),
                "the store's mask-fingerprint snapshot must consult probe terminality"
                        + " (review B11 — fingerprinting the transient fallback could"
                        + " keep engine-masked rows under a config label)");
        // The sentinel is the store's own (it was the literal "transient:" here until the
        // store had to tell it from a settled fingerprint): a home-made one reads as settled,
        // and a settled fingerprint that differs from the stored one makes the backfill walk
        // the dimension again, which on such a server would be at every start.
        assertTrue(Pattern.compile("isTerminalForActive\\(level\\)\\)\\s*\\{\\s*maskFp = "
                        + "dev\\.vox\\.lss\\.common\\.store\\.SqliteLodStore\\.perBootMaskFingerprint\\(\\);")
                        .matcher(source).find(),
                "the non-terminal snapshot must be the per-boot nonce sentinel, made by the store");
        assertTrue(!source.contains("\"transient:\""),
                "no second spelling of the sentinel beside the store's");
    }
}
