package dev.vox.lss.common.dh;

/**
 * Family matters as well as protocol: DH Support prefixes UTF-8 strings with UTF-16 length.
 *
 * <p>Protocol 17 (official DH 3.4.x) has the messages of protocol 16 byte for byte: checked
 * against the 3.3.3 and 3.4.1 jars, where every class under {@code core.network} has the same
 * bytecode and {@code SessionConfig} encodes the same entries in the same order. What 3.4
 * changed is the terrain's data format number (3, same layout as 2; see
 * {@link DhTerrainDecoder}). A server refuses a peer on the other number, and then ignores
 * that player until the next connection, so which of the two a session opens in is
 * remembered per server ({@link DhServerProtocolMemory}).
 */
public enum DhProfile {
    SUPPORT_15(15, true), OFFICIAL_15(15, false), OFFICIAL_16(16, false), OFFICIAL_17(17, false);
    private final int version;
    private final boolean support;
    DhProfile(int version, boolean support) { this.version = version; this.support = support; }
    public int version() { return version; }
    public boolean support() { return support; }
    /** Official DH 3.3.x and later: the profiles a terrain session can run on. */
    public boolean modernOfficial() { return !support && version >= 16; }
    public boolean regenerationFlag() { return modernOfficial(); }
    /** The modern official profile that speaks {@code version}, or null. */
    public static DhProfile modernOfficial(int version) {
        return version == 16 ? OFFICIAL_16 : version == 17 ? OFFICIAL_17 : null;
    }
}
