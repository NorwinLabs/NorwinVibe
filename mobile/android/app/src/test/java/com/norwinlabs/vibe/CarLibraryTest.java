package com.norwinlabs.vibe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

/** The Android Auto library: building it from the web UI's snapshot, search, "Continue", and which lyric line shows when. */
public class CarLibraryTest {
    private static final String SNAP = "{\"grid\":false,\"last\":\"3\",\"songs\":["
            + "{\"id\":\"1\",\"t\":\"Midnight City\",\"a\":\"M83\",\"al\":\"Hurry Up, We're Dreaming\",\"p\":\"/m/1.mp3\",\"d\":243},"
            + "{\"id\":\"2\",\"t\":\"Wait\",\"a\":\"M83\",\"al\":\"Hurry Up, We're Dreaming\",\"p\":\"/m/2.mp3\"},"
            + "{\"id\":\"3\",\"t\":\"Nightcall\",\"a\":\"Kavinsky\",\"al\":\"OutRun\",\"p\":\"\"},"
            + "{\"id\":\"3\",\"t\":\"duplicate id\"},{\"t\":\"no id\"},"
            + "{\"id\":\"4\",\"t\":\"Intro\",\"a\":\"\",\"al\":\"\"}],"
            + "\"lists\":[{\"id\":\"p1\",\"name\":\"Drive\",\"ids\":[\"3\",\"gone\",\"1\"]},{\"name\":\"no id\"}],"
            + "\"favs\":[\"2\",\"gone\"],\"recent\":[\"1\"],\"most\":[\"1\",\"2\"],\"stale\":[\"4\"]}";

    @Test public void parsesSongsAlbumsArtistsAndLists() {
        CarLibrary m = CarLibrary.parse(SNAP);
        assertEquals(4, m.songs.size());                         // the duplicate and the one without an id are dropped
        assertEquals(Arrays.asList("Hurry Up, We're Dreaming", "OutRun"), Arrays.asList(m.albums.keySet().toArray()));
        assertEquals(Arrays.asList("Kavinsky", "M83"), Arrays.asList(m.artists.keySet().toArray())); // A-Z
        assertEquals(Arrays.asList("1", "2"), m.albums.get("Hurry Up, We're Dreaming"));
        assertEquals(1, m.lists.size());
        assertEquals(Arrays.asList("3", "1"), m.listIds.get("p1")); // songs no longer in the library are left out
        assertEquals(Arrays.asList("2"), m.favs);
        assertEquals(Arrays.asList("1", "2"), m.most);
        assertEquals(Arrays.asList("4"), m.stale);
        assertTrue(!m.grid);
        assertEquals("", m.songs.get("3").path);                // web-player-only song
    }

    @Test public void brokenSnapshotsGiveAnEmptyLibrary() {
        assertEquals(0, CarLibrary.parse(null).songs.size());
        assertEquals(0, CarLibrary.parse("").songs.size());
        assertEquals(0, CarLibrary.parse("{not json").songs.size());
        assertEquals(0, CarLibrary.parse("{\"songs\":\"nope\"}").songs.size());
        assertTrue(CarLibrary.parse("{}").grid);                 // large tiles by default
    }

    @Test public void continuePrefersTheNativePlayersSong() {
        CarLibrary m = CarLibrary.parse(SNAP);
        assertEquals("2", m.resumeId("2"));
        assertEquals("3", m.resumeId("deleted-song"));           // falls back to the web UI's last song
        assertEquals("3", m.resumeId(null));
        assertNull(CarLibrary.parse("{\"songs\":[]}").resumeId(null));
    }

    @Test public void searchFindsAlbumsArtistsAndSongs() {
        CarLibrary m = CarLibrary.parse(SNAP);
        CarLibrary.Results r = m.search("m83", 5, 10);
        assertEquals(Arrays.asList("M83"), r.artists);
        assertTrue(r.songs.containsAll(Arrays.asList("1", "2")));
        r = m.search("night", 5, 10);
        assertEquals("3", r.songs.get(0));                       // "Nightcall" starts with it; "Midnight City" only contains it
        assertEquals(Arrays.asList("3", "1"), r.songs);
        assertEquals(Arrays.asList("Hurry Up, We're Dreaming"), m.search("hurry dreaming", 5, 10).albums);
        assertEquals(0, m.search("zzz", 5, 10).songs.size());
        assertEquals(0, m.search("  ", 5, 10).songs.size());
        assertEquals(1, m.search("m83", 5, 1).songs.size());     // capped
    }

    @Test public void scoreNeedsEveryWord() {
        assertEquals(0, CarLibrary.score("Midnight City", "midnight town"));
        assertEquals(100, CarLibrary.score("Midnight City!", "midnight city"));
        assertTrue(CarLibrary.score("Midnight City", "city") > CarLibrary.score("Velocity", "city"));
    }

    @Test public void lyricLineAt() {
        double[] t = { 0.0, 4.5, 9.0 };
        assertEquals(-1, CarLibrary.lineAt(t, -0.1));
        assertEquals(0, CarLibrary.lineAt(t, 0));
        assertEquals(0, CarLibrary.lineAt(t, 4.49));
        assertEquals(1, CarLibrary.lineAt(t, 4.5));
        assertEquals(2, CarLibrary.lineAt(t, 600));
        assertEquals(-1, CarLibrary.lineAt(new double[0], 3));
        assertEquals(-1, CarLibrary.lineAt(null, 3));
    }
}
