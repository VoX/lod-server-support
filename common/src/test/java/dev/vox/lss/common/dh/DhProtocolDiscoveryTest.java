package dev.vox.lss.common.dh;

import org.junit.jupiter.api.Test;
import java.io.*;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class DhProtocolDiscoveryTest {
    static byte[] official(DhProfile profile) throws Exception {
        return new DhProtocolCodec(profile,DhLimits.DEFAULT).encode(new DhMessage.CloseReason("Incompatible protocol version"));
    }
    static byte[] support() throws Exception {
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)) {
            out.writeShort(15);out.writeShort(1);
            String reason="Server protocol is outdated";
            out.writeInt(reason.length());out.write(reason.getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }
    @Test void defensiveEncoderControlsAndSupportPrefixDistinguishTheFamilies() throws Exception {
        assertEquals(DhProfile.OFFICIAL_15,DhProtocolDiscovery.advertised(official(DhProfile.OFFICIAL_15)));
        assertEquals(DhProfile.SUPPORT_15,DhProtocolDiscovery.advertised(support()));
        assertEquals(DhProfile.OFFICIAL_16,DhProtocolDiscovery.advertised(official(DhProfile.OFFICIAL_16)));
        assertEquals(DhProfile.OFFICIAL_17,DhProtocolDiscovery.advertised(official(DhProfile.OFFICIAL_17)),
                "DH 3.4.x answers in protocol 17");
    }
    /** Protocols 16 and 17 are one layout: only the number in the header tells them apart. */
    @Test void protocol17FramesAreProtocol16FramesUnderAnotherNumber() throws Exception {
        var cfg=new DhMessage.SessionConfig(DhMessage.GeneratorPlan.SURFACE_THEN_CHUNKS,2048,0,0,0,20,true,128,true,2048,50,500);
        for(var message:new DhMessage[]{cfg,new DhMessage.CloseReason("Incompatible protocol version")}) {
            byte[] sixteen=new DhProtocolCodec(DhProfile.OFFICIAL_16,DhLimits.DEFAULT).encode(message);
            byte[] seventeen=new DhProtocolCodec(DhProfile.OFFICIAL_17,DhLimits.DEFAULT).encode(message);
            assertEquals(17,DhProtocolDiscovery.version(seventeen));
            sixteen[1]=17;
            assertArrayEquals(sixteen,seventeen);
            assertEquals(DhProfile.OFFICIAL_17,DhProtocolDiscovery.advertised(seventeen));
            assertEquals(message,new DhProtocolCodec(DhProfile.OFFICIAL_17,DhLimits.DEFAULT).decode(seventeen));
        }
        assertSame(DhProfile.OFFICIAL_16,DhProfile.modernOfficial(16));assertSame(DhProfile.OFFICIAL_17,DhProfile.modernOfficial(17));
        assertNull(DhProfile.modernOfficial(15));assertNull(DhProfile.modernOfficial(18));
        assertTrue(DhProfile.OFFICIAL_17.regenerationFlag());assertFalse(DhProfile.OFFICIAL_15.modernOfficial());
        assertFalse(DhProfile.SUPPORT_15.modernOfficial());
    }
    @Test void anAsciiVersion15ConfigNeverGuessesItsProducerFamily() throws Exception {
        var cfg=new DhMessage.SessionConfig(DhMessage.GeneratorPlan.DISABLED,0,0,0,0,20,false,128,true,2048,50,500);
        byte[] old=new DhProtocolCodec(DhProfile.OFFICIAL_15,DhLimits.DEFAULT).encode(cfg);
        assertNull(DhProtocolDiscovery.advertised(old));
        assertEquals(DhProfile.OFFICIAL_16,DhProtocolDiscovery.advertised(
                new DhProtocolCodec(DhProfile.OFFICIAL_16,DhLimits.DEFAULT).encode(cfg)));
    }
    @Test void incompleteOrUnownedDataNeverChoosesAProtocol() throws Exception {
        assertThrows(DhCodecException.class,()->DhProtocolDiscovery.version(new byte[3]));
        assertNull(DhProtocolDiscovery.advertised(new byte[]{0,15,0,10}));
        assertNull(DhProtocolDiscovery.advertised(new byte[]{0,15,0,1,0,5,'a'}));
        assertThrows(DhCodecException.class,()->DhProtocolDiscovery.advertised(new byte[]{0,17,0,1}),
                "a cut-off protocol-17 frame is malformed, as a cut-off 16 one is");
        assertNull(DhProtocolDiscovery.advertised(new byte[]{0,18,0,1}),"a number this build does not know chooses nothing");
    }
}
