package com.bridge.mx;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The MediaStore library gate and download-tree scope, pinned against the exact
 * filenames found on the device (2026-10-14).
 *
 * <p>The gate decides which Download files become "present" rows. It must admit
 * release-named episodes ("Show - 03"), while still rejecting numbered
 * NON-episodes (music videos, pronunciation drills, recipes) so they can never
 * be matched to an anime.
 */
public class LibraryScannerTest {

    // ------------------------------------------------------- episode marker

    @Test
    public void releaseStyleEpisodesAreAdmitted() {
        String[] real = {
            "Shikkoku no Shaga The Animation - 01 [1080p-HEVC][hstream.moe][v2].mkv",
            "Immoral Game Master The Animation - 02 [1080p-HEVC][hstream.moe][v2].mkv",
            "Mayoiga no Onee-san The Animation - 01 [1080p-HEVC][hstream.moe][v2].mkv",
            "Joshi Luck! - 06 [1080p-HEVC][hstream.moe].mkv",
            "[Rhythm] Youjo Shenki 2 - 07 [1080p AAC][1C7B9C0A].mkv",
            "[Rhythm] Youjo Shenki - 12 END [BD 1080p Hi10p FLAC][1DD524AE].mkv",
            "[Piyoko] Sousou no Frieren - Marumaru no Mahou (Mini Anime) - 23 [WEB 1080p YT VP9 AAC 2.0] [0DA09CC1].mkv",
            "Show - 03.mkv",
            "Show - 03 1080p.mkv",
        };
        for (String name : real) {
            assertTrue("should be admitted: " + name, LibraryScanner.hasEpisodeMarker(name));
        }
    }

    @Test
    public void numberedNonEpisodesAreRejected() {
        String[] noise = {
            "Bunny Girl Senpai Ending _ Fukashigi no Carte - 8D AUDIO   Lyrics(1080P_60FPS).mp4",
            "Phonetic Transcriptions Test (IPA) _ 100 Questions _ English Pronunciation _ Phonetic Alphabet.webm",
            "[FULL_GAME VER] D_N_A _ 25\u6642.mp4",
            "His recipe for this eclair cake. 6 eggs,____1 c sugar,__4c milk.mp4",
        };
        for (String name : noise) {
            assertFalse("must be rejected: " + name, LibraryScanner.hasEpisodeMarker(name));
        }
    }

    @Test
    public void existingMarkersStillAdmitted() {
        String[] real = {
            "\u0627\u0644\u062d\u0644\u0642\u0629 2 Kanata kara.mp4", // Arabic
            "Attack on Titan - EP 06.mkv",
            "Naruto Episode 12.mp4",
            "Show Name S02E07.mkv",
        };
        for (String name : real) {
            assertTrue("should be admitted: " + name, LibraryScanner.hasEpisodeMarker(name));
        }
    }

    @Test
    public void nullIsNotAnEpisode() {
        assertFalse(LibraryScanner.hasEpisodeMarker(null));
    }

    @Test
    public void watchedMovieWithoutEpisodeMarkerIsAdmitted() {
        // The exact on-device filename that failed to complete:
        // "44" is title text, not an episode slot, but the watched ledger proves
        // the movie was watched, so it must enter the library as an unnumbered row.
        String name = "[Erai-raws]_Shibou_Yuugi_de_Meshi_wo_Kuu_-_44-Cloudy_Beach_"
                + "[1080p_NF_WEBRip_HEVC_AAC][MultiSub][8FE48A70].mkv";
        assertFalse("no explicit episode slot", LibraryScanner.hasEpisodeMarker(name));
        EpisodeParser.Parsed p = EpisodeParser.parse(name);
        Watched.clear();
        Watched.record(p.title, p.ep, PlaybackTracker.FINISH_PCT);
        assertTrue(LibraryScanner.admits(name));
    }

    @Test
    public void unwatchedMovieWithoutEpisodeMarkerIsRejected() {
        // Without watch evidence the same numbered-title file must stay out: it
        // is indistinguishable from numbered noise until the ledger proves it.
        String name = "[Erai-raws]_Unwatched_Yuugi_de_Meshi_wo_Kuu_-_44-Cloudy_Beach_"
                + "[1080p_NF_WEBRip_HEVC_AAC][MultiSub][8FE48A70].mkv";
        Watched.clear();
        assertFalse(LibraryScanner.admits(name));
    }

    @Test
    public void watchedShortTitleWithoutEpisodeMarkerIsRejected() {
        // Regression: "master 14.mp4" was once played to 100%, but "master" is a
        // short generic stem and the file has no episode slot. Playback evidence
        // alone must not admit it and match it to a long series.
        String name = "master 14.mp4";
        EpisodeParser.Parsed p = EpisodeParser.parse(name);
        Watched.clear();
        Watched.record(p.title, p.ep, PlaybackTracker.FINISH_PCT);
        assertFalse(LibraryScanner.admits(name));
    }

    // ---------------------------------------------------------- folder scope
    //
    // Root-only (2026-10-14): only files sitting DIRECTLY in a Download folder
    // count. A batch filed under a sub-folder (Download/<Series>/...) is out of
    // scope, so an unwatched batch can never be written to MAL as watched.

    @Test
    public void modernRelativePathAcceptsTheDownloadRoot() {
        // API 29+ RELATIVE_PATH is the containing directory, trailing slash.
        assertTrue(LibraryScanner.isDownloadRoot("/download/", ""));
        assertTrue(LibraryScanner.isDownloadRoot("/downloads/", ""));
    }

    @Test
    public void modernRelativePathRejectsSubFoldersAndOtherTrees() {
        assertFalse(LibraryScanner.isDownloadRoot("/download/video/", ""));
        assertFalse(LibraryScanner.isDownloadRoot("/download/Youjo Shenki 2 [1080p][Rhythm]/", ""));
        assertFalse(LibraryScanner.isDownloadRoot("/downloads/sub/", ""));
        assertFalse(LibraryScanner.isDownloadRoot("/movies/", ""));
        assertFalse(LibraryScanner.isDownloadRoot("/other/download/", ""));
        assertFalse(LibraryScanner.isDownloadRoot("/dcim/downloaded/", ""));
    }

    @Test
    public void legacyAbsolutePathAcceptsRootFilesOnly() {
        String base = "/storage/emulated/0";
        assertTrue(LibraryScanner.isDownloadRoot(base + "/download/x.mkv", base));
        assertTrue(LibraryScanner.isDownloadRoot(base + "/downloads/x.mkv", base));
        // A sub-folder file is rejected.
        assertFalse(LibraryScanner.isDownloadRoot(base + "/download/Youjo Shenki 2 [1080p][Rhythm]/x.mkv", base));
        assertFalse(LibraryScanner.isDownloadRoot(base + "/pictures/x.mkv", base));
    }

    @Test
    public void nullPathIsRejected() {
        assertFalse(LibraryScanner.isDownloadRoot(null, ""));
    }

    @Test
    public void bareEMarkerIsAnEpisodeFile() {
        // 2026-11-13: "E07" (one letter) was not recognised here, so the file the
        // user watched to 100% never even entered the library scan.
        assertTrue(LibraryScanner.hasEpisodeMarker(
                "Tensei shitara Ken deshita II E07.1080p.BILI.WEB-DL.AAC2.0.H.264-VARYG.mkv"));
        assertTrue(LibraryScanner.hasEpisodeMarker("Some Show E03 [1080p].mkv"));
        assertFalse(LibraryScanner.hasEpisodeMarker("Some Show WEB-DL 1080p.mkv"));
        assertFalse(LibraryScanner.hasEpisodeMarker("Mahmoud Al Husary - Surah Yusuf.mp3"));
    }
}
