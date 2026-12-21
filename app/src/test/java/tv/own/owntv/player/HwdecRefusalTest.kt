package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WPF-D2: lines as mpv logged them on the onn (21 Dec 2026). */
class HwdecRefusalTest {

    @Test fun `the onn's MPEG-4 refusals are recognised, with and without a codec pointer`() {
        assertEquals("mpeg4", HwdecRefusal.refusedCodec("ffmpeg/video", 20, "mpeg4_mediacodec: MediaCodec 0x0 failed to start"))
        assertEquals("mpeg4", HwdecRefusal.refusedCodec("ffmpeg/video:", 20, "mpeg4_mediacodec: MediaCodec 0xeaf52610 failed to start"))
    }

    @Test fun `MPEG-4 and MPEG-2 refusals go straight to software`() {
        assertTrue(HwdecRefusal.straightToSoftware("mpeg4"))
        assertTrue(HwdecRefusal.straightToSoftware("mpeg2"))
        assertTrue(HwdecRefusal.straightToSoftware("vc1"))
    }

    @Test fun `H264, HEVC, VP9 and AV1 keep the retry ladder (busy decoders, 4K)`() {
        for (codec in listOf("h264", "hevc", "vp9", "av1", "HEVC")) {
            assertEquals(codec.lowercase(), HwdecRefusal.refusedCodec("ffmpeg/video", 20, "${codec.lowercase()}_mediacodec: MediaCodec 0x0 failed to start"))
            assertFalse(codec, HwdecRefusal.straightToSoftware(codec))
        }
    }

    @Test fun `the profile warning MPEG-2 also logs while it plays in hardware is not a refusal`() {
        assertNull(HwdecRefusal.refusedCodec("ffmpeg/video", 30, "mpeg2_mediacodec: Unsupported or unknown profile"))
        assertNull(HwdecRefusal.refusedCodec("ffmpeg/video", 30, "mpeg4_mediacodec: Unsupported or unknown profile"))
    }

    @Test fun `other errors, other prefixes and warning-level copies are not refusals`() {
        assertNull(HwdecRefusal.refusedCodec("ffmpeg/video", 20, "mpeg4_mediacodec: Failed to configure context"))
        assertNull(HwdecRefusal.refusedCodec("ffmpeg/video", 20, "mpeg4_mediacodec: Both surface and native_window are NULL"))
        assertNull(HwdecRefusal.refusedCodec("vd", 20, "Could not open codec."))
        assertNull(HwdecRefusal.refusedCodec("ffmpeg/audio", 20, "mpeg4_mediacodec: MediaCodec 0x0 failed to start"))
        assertNull(HwdecRefusal.refusedCodec("ffmpeg/video", 30, "mpeg4_mediacodec: MediaCodec 0x0 failed to start"))
        assertNull(HwdecRefusal.refusedCodec("ffmpeg", 20, "http: HTTP error 404 Not Found"))
    }
}
