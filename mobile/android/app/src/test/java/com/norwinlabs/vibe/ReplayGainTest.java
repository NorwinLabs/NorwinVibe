package com.norwinlabs.vibe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Reading the volume-levelling (ReplayGain) tags, per song and per album, from MP3 (ID3v2.3 / 2.4) and FLAC files built here. */
public class ReplayGainTest {
    private static byte[] txxx(String desc, String value, boolean v4) {
        byte[] body = ("\u0000" + desc + "\u0000" + value).getBytes(StandardCharsets.ISO_8859_1); // encoding 0 + "desc\0value"
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write('T'); o.write('X'); o.write('X'); o.write('X');
        int n = body.length;
        if (v4) { o.write((n >> 21) & 0x7f); o.write((n >> 14) & 0x7f); o.write((n >> 7) & 0x7f); o.write(n & 0x7f); }
        else { o.write(n >>> 24); o.write(n >>> 16); o.write(n >>> 8); o.write(n); }
        o.write(0); o.write(0); o.write(body, 0, n);
        return o.toByteArray();
    }

    private static File mp3(int version, String track, String album) throws Exception {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        if (track != null) frames.write(txxx("REPLAYGAIN_TRACK_GAIN", track, version == 4));
        if (album != null) frames.write(txxx("replaygain_album_gain", album, version == 4));
        int size = frames.size() + 32; // + padding
        File f = File.createTempFile("rgtest", ".mp3"); f.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[]{ 'I', 'D', '3', (byte) version, 0, 0, (byte) ((size >> 21) & 0x7f), (byte) ((size >> 14) & 0x7f), (byte) ((size >> 7) & 0x7f), (byte) (size & 0x7f) });
            frames.writeTo(out); out.write(new byte[32]); out.write(new byte[]{ (byte) 0xff, (byte) 0xfb, 0, 0 });
        }
        return f;
    }

    private static void le32(ByteArrayOutputStream o, int v) { o.write(v); o.write(v >>> 8); o.write(v >>> 16); o.write(v >>> 24); }

    private static File flac(String... comments) throws Exception {
        ByteArrayOutputStream vc = new ByteArrayOutputStream();
        byte[] vendor = "test".getBytes(StandardCharsets.UTF_8);
        le32(vc, vendor.length); vc.write(vendor); le32(vc, comments.length);
        for (String c : comments) { byte[] b = c.getBytes(StandardCharsets.UTF_8); le32(vc, b.length); vc.write(b); }
        File f = File.createTempFile("rgtest", ".flac"); f.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[]{ 'f', 'L', 'a', 'C' });
            out.write(new byte[]{ 0, 0, 0, 34 }); out.write(new byte[34]);            // STREAMINFO
            int n = vc.size(); out.write(new byte[]{ (byte) (0x80 | 4), (byte) (n >> 16), (byte) (n >> 8), (byte) n }); // last block: VORBIS_COMMENT
            vc.writeTo(out);
        }
        return f;
    }

    @Test public void id3v23TrackAndAlbum() throws Exception {
        File f = mp3(3, "-6.50 dB", "-3.20 dB");
        assertEquals(-6.5f, ReplayGain.read(f.getPath(), false), 0.001);
        assertEquals(-3.2f, ReplayGain.read(f.getPath(), true), 0.001);
        assertEquals(-6.5f, ReplayGain.read(f.getPath()), 0.001); // per song by default
    }

    @Test public void id3v24AndFallbacks() throws Exception {
        File onlyTrack = mp3(4, "+1,5 dB", null);                 // comma decimal, plus sign
        assertEquals(1.5f, ReplayGain.read(onlyTrack.getPath(), true), 0.001); // per album falls back to the song's level
        File onlyAlbum = mp3(4, null, "-2 dB");
        assertEquals(-2f, ReplayGain.read(onlyAlbum.getPath(), false), 0.001);
        assertNull(ReplayGain.read(mp3(3, null, null).getPath(), false));
    }

    @Test public void flacComments() throws Exception {
        File f = flac("TITLE=x", "REPLAYGAIN_TRACK_GAIN=-7.00 dB", "REPLAYGAIN_ALBUM_GAIN=-4.25 dB");
        assertEquals(-7f, ReplayGain.read(f.getPath(), false), 0.001);
        assertEquals(-4.25f, ReplayGain.read(f.getPath(), true), 0.001);
        assertNull(ReplayGain.read(flac("TITLE=no gain").getPath(), false));
    }

    @Test public void unreadableFiles() throws Exception {
        assertNull(ReplayGain.read("/does/not/exist.mp3"));
        File junk = File.createTempFile("rgtest", ".bin"); junk.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(junk)) { out.write("hello world".getBytes(StandardCharsets.US_ASCII)); }
        assertNull(ReplayGain.read(junk.getPath()));
        assertNull(ReplayGain.parseDb("loud"));
        assertNull(ReplayGain.pick(null, true));
    }
}
