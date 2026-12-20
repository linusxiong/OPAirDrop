package com.oshare.airdrop.receive;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class PublishFastMoveTest {

    @Test
    public void mapsPrimaryEmulatedPathToLowerMediaPath() {
        assertEquals(
                "/data/media/0/Download/AirDrop/一加_13_17.0.1.202_全量包 (4).zip",
                Publish.toLowerMediaPath("/storage/emulated/0/Download/AirDrop/一加_13_17.0.1.202_全量包 (4).zip"));
        assertEquals(
                "/data/media/0/Android/data/com.oshare.airdrop/files/Download/_staging/abc-1/test.zip",
                Publish.toLowerMediaPath("/storage/emulated/0/Android/data/com.oshare.airdrop/files/Download/_staging/abc-1/test.zip"));
    }

    @Test
    public void rejectsNonPrimaryOrUnsafePaths() {
        assertNull(Publish.toLowerMediaPath(null));
        assertNull(Publish.toLowerMediaPath("/storage/emulated/0/"));
        assertNull(Publish.toLowerMediaPath("/storage/emulated/10/Download/a.zip"));
        assertNull(Publish.toLowerMediaPath("/data/user/0/com.oshare.airdrop/files/a.zip"));
        assertNull(Publish.toLowerMediaPath("/storage/emulated/0/Download/../secret"));
        assertNull(Publish.toLowerMediaPath("/storage/emulated/0/Download/a\nb.zip"));
    }

    @Test
    public void shellQuoteEscapesSingleQuotesSafely() {
        assertEquals("'/data/media/0/Download/a b (1).zip'",
                Publish.shellQuote("/data/media/0/Download/a b (1).zip"));
        assertEquals("'/data/media/0/Download/it'\\''s $HOME.zip'",
                Publish.shellQuote("/data/media/0/Download/it's $HOME.zip"));
    }

    @Test
    public void batchFastMoveScriptBatchesChownChmodChconOncePerGroup() {
        String script = Publish.buildBatchFastMoveScript(
                Arrays.asList("/data/media/0/src/a.mp4", "/data/media/0/src/b.mp4", "/data/media/0/src/c.mp4"),
                Arrays.asList("/data/media/0/DCIM/AirDrop/.pending-1-a.mp4",
                        "/data/media/0/DCIM/AirDrop/.pending-2-b.mp4",
                        "/data/media/0/DCIM/AirDrop/.pending-3-c.mp4"),
                Arrays.asList(0, 1, 2));
        assertTrue(script.contains("stat -c '%u:%g %a %C'"));
        assertEquals(1, countOccurrences(script, "chown \"$ug\" \"$@\""));
        assertEquals(1, countOccurrences(script, "chmod \"$mode\" \"$@\""));
        assertEquals(1, countOccurrences(script, "chcon \"$ctx\" \"$@\""));
        assertEquals(3, countOccurrences(script, "mv -f "));
        assertFalse(script.contains("stat -c %s"));
    }

    @Test
    public void uniqueFallbackNamePreservesExtensionAndDifferentiatesSalt() {
        assertEquals("IMG_0001_23456789.MOV",
                Publish.buildUniqueFallbackName("IMG_0001.MOV", 1_723_456_789L, 0));
        assertEquals("IMG_0001_23456789_7.MOV",
                Publish.buildUniqueFallbackName("IMG_0001.MOV", 1_723_456_789L, 7));
        assertEquals("README_23456789_2",
                Publish.buildUniqueFallbackName("README", 1_723_456_789L, 2));
    }

    @Test
    public void targetNameKeyIsCaseInsensitiveWithinSameDirectory() {
        assertEquals(
                Publish.targetNameKey("Movies/AirDrop", "Clip.MOV"),
                Publish.targetNameKey("Movies/AirDrop", "clip.mov"));
        assertFalse(Publish.targetNameKey("Movies/AirDrop", "Clip.MOV")
                .equals(Publish.targetNameKey("Download/AirDrop", "Clip.MOV")));
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    /** No worker is left running behind an interrupted caller, and an Error is attributed, not lost. */
    @Test
    public void gatherAllWaitsForEveryWorkerAndKeepsTheirErrors() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        java.util.concurrent.atomic.AtomicBoolean slowDone = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            java.util.List<java.util.concurrent.Future<String>> futures = new java.util.ArrayList<>();
            futures.add(pool.submit(() -> "a"));
            futures.add(pool.submit(() -> {
                throw new StackOverflowError("deep");
            }));
            futures.add(pool.submit(() -> {
                Thread.sleep(300);
                slowDone.set(true);
                return "c";
            }));
            Thread.currentThread().interrupt();
            Publish.Gathered<String> got = Publish.gatherAll(futures);
            // Remembered and returned (the caller passes it on after its clean-up), not thrown.
            Thread.interrupted();
            assertTrue(got.interrupted);
            assertTrue(slowDone.get());
            assertEquals(java.util.Arrays.asList("a", null, "c"), got.results);
            assertTrue(String.valueOf(got.errors.get(1)), got.errors.get(1) instanceof StackOverflowError);
            assertNull(got.errors.get(0));
        } finally {
            pool.shutdownNow();
        }
    }

    /** Pending items over real staged files (the sources exist), in the sender's order. */
    private static java.util.List<Publish.PendingItem> pending(java.io.File dir, String... names) throws Exception {
        java.util.List<Publish.PendingItem> out = new java.util.ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            java.io.File source = new java.io.File(dir, i + "-" + names[i]);
            java.nio.file.Files.write(source.toPath(), new byte[] {1, 2, 3, 4, 5});
            out.add(new Publish.PendingItem(source, names[i], "DCIM/AirDrop/", null, 5, null, null, false));
        }
        return out;
    }

    private static void delete(java.io.File dir) {
        java.io.File[] files = dir.listFiles();
        if (files != null) {
            for (java.io.File f : files) {
                f.delete();
            }
        }
        dir.delete();
    }

    private static Publish.CommitOutcome saved(Publish.PendingItem item, int i) {
        return new Publish.CommitOutcome(new Publish.Entry(item.name + "#" + i, "DCIM/AirDrop", item.expectedSize, null),
                null, null);
    }

    /**
     * The commit phase itself (Publish.commitAll), with a pool: whatever order the commits finish
     * in -- here the first file last -- the entries are in the sender's; a group of one name is
     * committed on the calling thread with the system's own naming until one meets the 32-name
     * limit, and the rest of the group goes to the pool with a unique name at once.
     */
    @Test
    public void resultsKeepTheSendersOrder() throws Exception {
        java.io.File dir = java.nio.file.Files.createTempDirectory("publish-order").toFile();
        java.util.List<Publish.PendingItem> pending = pending(dir,
                "a.jpg", "b.jpg", "dup.mov", "c.jpg", "DUP.mov", "dup.mov", "d.jpg");
        java.util.List<String> calls = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            Publish.Committed c = Publish.commitAll(pending, pool, (item, unique, salt) -> {
                int i = pending.indexOf(item);
                try {
                    Thread.sleep((pending.size() - i) * 40L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (i == 4) {
                    item.hitUniqueLimit = true;
                }
                calls.add(i + ":" + unique + ":" + salt + ":" + Thread.currentThread().getName().startsWith("pool"));
                return saved(item, i);
            }, item -> org.junit.Assert.fail("nothing to delete: " + item.name));
            java.util.List<String> names = new java.util.ArrayList<>();
            for (Publish.Entry e : c.entries) {
                names.add(e.name);
            }
            assertEquals(Arrays.asList("a.jpg#0", "b.jpg#1", "dup.mov#2", "c.jpg#3", "DUP.mov#4", "dup.mov#5", "d.jpg#6"), names);
            assertEquals(35L, c.landed);
            assertTrue(c.skipped.isEmpty());
            assertFalse(c.interrupted);
            // dup.mov, DUP.mov, dup.mov: one name in one directory. The first two here, in order,
            // with the system's naming; the third, after the limit, unique and in the pool.
            assertTrue(calls.toString(), calls.contains("2:false:1:false") && calls.contains("4:false:2:false")
                    && calls.contains("5:true:3:true"));
            assertTrue(calls.toString(), calls.indexOf("2:false:1:false") < calls.indexOf("4:false:2:false"));
            assertTrue(calls.toString(), calls.contains("0:false:0:true") && calls.contains("6:false:0:true"));
        } finally {
            pool.shutdownNow();
            delete(dir);
        }
    }

    /**
     * A commit that throws -- an Error included -- is that one file's, with a pool and without:
     * one published before the throw is kept and said as saved; a row a fast move filled, or whose
     * staged copy is gone, is never deleted; only one whose bytes are still in staging goes.
     */
    @Test
    public void anErrorInACommitNeverDeletesAPublishedOrMovedFile() throws Exception {
        for (boolean withPool : new boolean[] {true, false}) {
            java.io.File dir = java.nio.file.Files.createTempDirectory("publish-error").toFile();
            java.util.List<Publish.PendingItem> pending = pending(dir,
                    "ok.jpg", "published.jpg", "moved.mov", "staged.png", "gone.bin");
            pending.get(2).fastMoved = true;
            assertTrue(pending.get(4).source.delete());
            java.util.List<String> deleted = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            java.util.concurrent.ExecutorService pool = withPool ? java.util.concurrent.Executors.newFixedThreadPool(4) : null;
            try {
                Publish.Committed c = Publish.commitAll(pending, pool, (item, unique, salt) -> {
                    int i = pending.indexOf(item);
                    switch (i) {
                        case 1:
                            item.committed = true;
                            throw new StackOverflowError("reading the name back");
                        case 2:
                            throw new OutOfMemoryError("before the commit");
                        case 3:
                            throw new AssertionError("before the commit");
                        case 4:
                            throw new LinkageError("before the commit");
                        default:
                            return saved(item, i);
                    }
                }, item -> deleted.add(item.name));
                java.util.List<String> names = new java.util.ArrayList<>();
                for (Publish.Entry e : c.entries) {
                    names.add(e.name);
                }
                assertEquals(withPool + "", Arrays.asList("ok.jpg#0", "published.jpg"), names);
                assertEquals(10L, c.landed);
                assertEquals(withPool + "", Arrays.asList("staged.png"), deleted);
                assertEquals(new java.util.HashSet<>(Arrays.asList("moved.mov", "staged.png", "gone.bin")),
                        new java.util.HashSet<>(c.skipped));
                assertFalse(c.reason.isEmpty());
            } finally {
                if (pool != null) {
                    pool.shutdownNow();
                }
                delete(dir);
            }
        }
    }

    /**
     * A move whose answer was lost: the source is gone, so the bytes are in the target -- if the
     * target holds them all. One that does not is not taken as moved (it would be published
     * truncated), and its row is not one to delete either.
     */
    @Test
    public void aMoveWhoseAnswerWasLostIsTakenAsDoneOnlyWithAllItsBytes() throws Exception {
        java.io.File dir = java.nio.file.Files.createTempDirectory("publish-move").toFile();
        java.io.File moved = new java.io.File(dir, "moved.bin");
        java.io.File stayed = new java.io.File(dir, "stayed.bin");
        assertTrue(stayed.createNewFile());
        Publish.PendingItem a = new Publish.PendingItem(moved, "moved.bin", "Download/AirDrop/", null, 5, "s1", "d1", false);
        Publish.PendingItem b = new Publish.PendingItem(stayed, "stayed.bin", "Download/AirDrop/", null, 5, "s2", "d2", false);
        Publish.PendingItem c = new Publish.PendingItem(moved, "ok.bin", "Download/AirDrop/", null, 5, "s3", "d3", false);
        Publish.PendingItem d = new Publish.PendingItem(moved, "short.bin", "Download/AirDrop/", null, 5, "s4", "d4", false);
        c.fastMoved = true;
        java.util.Map<Publish.PendingItem, Long> target = new java.util.IdentityHashMap<>();
        target.put(a, 5L);
        target.put(b, 0L);
        target.put(d, 3L);
        assertEquals(1, Publish.reconcileMoved(Arrays.asList(a, b, c, d), item -> target.getOrDefault(item, -1L)));
        assertTrue(a.fastMoved);
        assertFalse(b.fastMoved);
        assertFalse(d.fastMoved);
        assertFalse(Publish.mayDelete(a) || Publish.mayDelete(c) || Publish.mayDelete(d));
        assertTrue(Publish.mayDelete(b));
        assertTrue(stayed.delete() && dir.delete());
    }
}
