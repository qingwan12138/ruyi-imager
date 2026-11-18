// Copyright (c) 2026 Glavo
// SPDX-License-Identifier: MPL-2.0

package org.glavo.ruyi.imager.core.image;

import kala.compress.compressors.CompressorException;
import kala.compress.compressors.CompressorOutputStream;
import kala.compress.compressors.CompressorStreamFactory;
import org.glavo.ruyi.imager.core.AppDirectories;
import org.glavo.ruyi.imager.core.ProgressEvent;
import org.glavo.ruyi.imager.core.ProgressReporter;
import org.glavo.ruyi.imager.core.StrategySupport;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests for Ruyi image artifact materialization.
@NotNullByDefault
public final class RuyiImageMaterializerTest {
    /// Progress reporter that ignores progress events.
    private static final ProgressReporter NO_PROGRESS = _ -> {
    };

    /// Compressor stream factory with optional compressor modules loaded through ServiceLoader.
    private static final CompressorStreamFactory COMPRESSOR_STREAMS =
            CompressorStreamFactory.DEFAULT.withInstalledProviders();

    /// Verifies raw distfiles are copied into the artifact directory.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesRawDistfile(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "raw image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.raw");
        Files.createDirectories(source.getParent());
        Files.write(source, content);

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.raw", null, "image.raw");
        ArrayList<ProgressEvent> progress = new ArrayList<>();
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, progress::add);

        assertEquals(artifactDirectory.resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
        ProgressEvent last = progress.getLast();
        assertEquals("materialize", last.stage());
        assertEquals("Prepared image board-image/test-board(1.0.0)", last.message());
        assertEquals(1L, last.currentBytes());
        assertEquals(1L, last.totalBytes());
    }

    /// Keeps the staged first component when cleanup runs before materializing the second component.
    @Test
    public void protectsManagedInputsAndOutputFromCleanup(@TempDir Path root) throws Exception {
        Path cache = root.resolve("cache");
        Path first = Files.writeString(Files.createDirectories(cache.resolve("downloads/test/board-image/combo/1"))
                .resolve("first.raw"), "first partition");
        Path second = Files.writeString(Files.createDirectories(cache.resolve("artifacts/test/board-image/combo/1"))
                .resolve("second.raw"), "second partition");
        RuyiDistfile firstDistfile = image("first.raw", "raw", "first.raw").distfiles().getFirst();
        RuyiDistfile secondDistfile = image("second.raw", "raw", "second.raw").distfiles().getFirst();
        var image = new ImageEntry("test", "board-image", "combo", "2", null, "board-image/combo", "Combo",
                "Vendor", "board", "generic", "dd-v1", Map.of("first", "first.raw", "second", "second.raw"),
                List.of(firstDistfile, secondDistfile), StrategySupport.SUPPORTED);
        Path artifacts = cache.resolve("artifacts/test/board-image/combo/2");
        var cacheService = new ImageCacheService(new AppDirectories(root.resolve("config"), cache));
        AtomicInteger events = new AtomicInteger();
        Path result = new RuyiImageMaterializer().materialize(image, List.of(first, second), artifacts, cache, event -> {
            if (event.stage().equals("materialize") && events.incrementAndGet() == 2) {
                assertEquals(0, cacheService.cleanPartials().removedFiles());
                assertEquals(0, cacheService.cleanAll().removedFiles());
            }
        });
        assertTrue(events.get() >= 2);
        assertEquals("first partition", Files.readString(result.resolve("first.raw")));
        assertEquals("second partition", Files.readString(result.resolve("second.raw")));
    }

    /// Protects both possible owners of an artifact whose name resembles a working directory.
    @ParameterizedTest
    @ValueSource(strings = {".staging-1-123", "1.tmp-123", "1.old-123"})
    public void locksBothOwnersOfWorkingNameInput(String version, @TempDir Path cache) throws IOException {
        Path artifact = cache.resolve("artifacts/repo/board-image/board").resolve(version).resolve("image.raw");
        Files.createDirectories(artifact.getParent());
        Files.writeString(artifact, "input");
        Path lockParent = cache.resolve("downloads/repo/board-image/board");

        try (var leases = CacheInputLeases.acquire(cache, lockParent.resolve("2.lock"), List.of(artifact));
             var literal = CacheLock.acquireVersion(cache, lockParent.resolve(version + ".lock"));
             var owner = CacheLock.acquireVersion(cache, lockParent.resolve("1.lock"))) {
            assertNull(literal);
            assertNull(owner);
        }
    }

    /// Full cleanup does not see standalone work or backups as independent versions.
    @Test
    public void standaloneWorkingArtifactsSurviveFullCleanup(@TempDir Path root) throws Exception {
        Path cache = Files.createDirectory(root.resolve("cache"));
        Path first = Files.writeString(root.resolve("first.raw"), "first partition");
        Path second = Files.writeString(root.resolve("second.raw"), "second partition");
        var combo = new ImageEntry("test", "board-image", "combo", "1", null, "board-image/combo", "Combo",
                "Vendor", "board", "generic", "dd-v1", Map.of("first", "first.raw", "second", "second.raw"),
                List.of(image("first.raw", "raw", "first.raw").distfiles().getFirst(),
                        image("second.raw", "raw", "second.raw").distfiles().getFirst()), StrategySupport.SUPPORTED);
        Path target = cache.resolve("artifacts/test/board-image/combo/1");
        Path backup = Files.writeString(Files.createDirectories(target.resolveSibling(".ruyi-replaced-10"))
                .resolve("old.raw"), "backup");
        var service = new ImageCacheService(new AppDirectories(root.resolve("config"), cache));
        AtomicInteger events = new AtomicInteger();

        Path result = new RuyiImageMaterializer().materialize(combo, List.of(first, second), target, event -> {
            if (event.stage().equals("materialize") && events.incrementAndGet() == 2) {
                assertEquals(0, service.cleanAll().removedFiles());
            }
        });
        assertEquals("backup", Files.readString(backup));
        assertEquals("first partition", Files.readString(result.resolve("first.raw")));
        assertEquals("second partition", Files.readString(result.resolve("second.raw")));
        assertFalse(Files.exists(cache.resolve("downloads")));
    }

    /// A standalone output path resembling a cache does not create cache infrastructure.
    @Test
    public void doesNotInferCacheRootForStandaloneMaterialization(@TempDir Path root) throws Exception {
        Path source = Files.writeString(root.resolve("image.raw"), "raw image");
        Path output = root.resolve("artifacts/team/board/image/1");
        Path result = new RuyiImageMaterializer().materialize(
                image("image.raw", "raw", "image.raw"), List.of(source), output, NO_PROGRESS);
        assertEquals("raw image", Files.readString(result));
        assertFalse(Files.exists(root.resolve("downloads")));
    }

    /// Verifies successful materialization replaces stale files from previous runs.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void replacesExistingArtifactDirectory(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "new raw image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.raw");
        Files.createDirectories(source.getParent());
        Files.write(source, content);

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        Files.createDirectories(artifactDirectory);
        Files.writeString(artifactDirectory.resolve("stale.raw"), "stale");
        ImageEntry image = image("image.raw", null, "image.raw");

        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
        assertFalse(Files.exists(artifactDirectory.resolve("stale.raw")));
    }

    /// Verifies stale partition files are not accepted when the current materialization does not produce them.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsMissingPartitionEvenWhenOldArtifactExists(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("image.zip");
        Files.createDirectories(source.getParent());
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(source))) {
            output.putNextEntry(new ZipEntry("other.raw"));
            output.write("other".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        Files.createDirectories(artifactDirectory);
        Files.writeString(artifactDirectory.resolve("image.raw"), "stale");
        ImageEntry image = image("image.zip", null, "image.raw");

        assertThrows(IOException.class, () -> new RuyiImageMaterializer().materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertEquals("stale", Files.readString(artifactDirectory.resolve("image.raw")));
    }

    /// Verifies bare gzip distfiles are decompressed.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesGzipDistfile(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "gzip image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.raw.gz");
        Files.createDirectories(source.getParent());
        try (GZIPOutputStream output = new GZIPOutputStream(Files.newOutputStream(source))) {
            output.write(content);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.raw.gz", null, "image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Rejects a compressed entry whose expanded content exceeds the per-entry limit.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsExpandedEntryOverLimit(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "expanded image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.raw.gz");
        Files.createDirectories(source.getParent());
        try (GZIPOutputStream output = new GZIPOutputStream(Files.newOutputStream(source))) {
            output.write(content);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.raw.gz", null, "image.raw");
        RuyiImageMaterializer materializer = new RuyiImageMaterializer(4L, 1024L, 10, 0L);

        assertThrows(IOException.class, () -> materializer.materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertFalse(Files.exists(artifactDirectory));
    }

    /// Rejects archive output whose combined expanded content exceeds the aggregate limit.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsAggregateExpansionOverLimit(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("image.zip");
        Files.createDirectories(source.getParent());
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(source))) {
            output.putNextEntry(new ZipEntry("first.raw"));
            output.write("1234".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
            output.putNextEntry(new ZipEntry("second.raw"));
            output.write("5678".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.zip", null, "first.raw");
        RuyiImageMaterializer materializer = new RuyiImageMaterializer(8L, 6L, 10, 0L);

        assertThrows(IOException.class, () -> materializer.materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertFalse(Files.exists(artifactDirectory));
    }

    /// Rejects archives that exceed the traversal entry-count limit.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsArchiveEntryCountOverLimit(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("image.zip");
        Files.createDirectories(source.getParent());
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(source))) {
            for (String name : List.of("first.raw", "second.raw", "third.raw")) {
                output.putNextEntry(new ZipEntry(name));
                output.write(name.getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.zip", null, "first.raw");
        RuyiImageMaterializer materializer = new RuyiImageMaterializer(1024L, 4096L, 2, 0L);

        assertThrows(IOException.class, () -> materializer.materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertFalse(Files.exists(artifactDirectory));
    }

    /// Rejects oversized GNU long-name metadata before the TAR parser expands it in memory.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsOversizedTarMetadata(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("image.tar");
        Files.createDirectories(source.getParent());
        try (OutputStream output = Files.newOutputStream(source)) {
            writeTarHeader(output, "././@LongLink", 2L * 1024L * 1024L, (byte) 'L');
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.tar", "tar", "image.raw");
        RuyiImageMaterializer materializer = new RuyiImageMaterializer(4096L, 8192L, 100, 0L);

        IOException failure = assertThrows(IOException.class, () -> materializer.materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertTrue(failure.getMessage().contains("TAR metadata"));
        assertFalse(Files.exists(artifactDirectory));
    }

    /// Rejects invalid TAR checksums before malformed metadata can bypass size accounting.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsInvalidTarMetadataChecksum(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("invalid-checksum.tar");
        Files.createDirectories(source.getParent());
        for (byte invalidChecksumByte : List.of((byte) '1', (byte) 'x')) {
            byte[] header = createTarHeader("././@LongLink", 2L * 1024L * 1024L, (byte) 'L');
            header[148] = invalidChecksumByte;
            Files.write(source, header);

            Path artifactDirectory = temporaryDirectory.resolve("artifacts");
            ImageEntry image = image("invalid-checksum.tar", "tar", "image.raw");
            RuyiImageMaterializer materializer = new RuyiImageMaterializer(4096L, 8192L, 100, 0L);

            IOException failure = assertThrows(IOException.class, () -> materializer.materialize(
                    image,
                    List.of(source),
                    artifactDirectory,
                    NO_PROGRESS));
            assertTrue(failure.getMessage().contains("checksum"));
            assertFalse(Files.exists(artifactDirectory));
        }
    }

    /// Rejects old GNU sparse TAR entries before their extension records are parsed.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsOldGnuSparseTarEntry(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("gnu-sparse.tar");
        Files.createDirectories(source.getParent());
        try (OutputStream output = Files.newOutputStream(source)) {
            writeTarHeader(output, "image.raw", 0L, (byte) 'S');
            finishTar(output);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("gnu-sparse.tar", "tar", "image.raw");
        RuyiImageMaterializer materializer = new RuyiImageMaterializer(4096L, 8192L, 100, 0L);

        IOException failure = assertThrows(IOException.class, () -> materializer.materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertTrue(failure.getMessage().contains("Sparse TAR"));
        assertFalse(Files.exists(artifactDirectory));
    }

    /// Rejects PAX sparse TAR declarations before their sparse maps are parsed.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsPaxSparseTarEntry(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("pax-sparse.tar");
        Files.createDirectories(source.getParent());
        byte[] sparseMetadata = "22 GNU.sparse.major=1\n".getBytes(StandardCharsets.UTF_8);
        try (OutputStream output = Files.newOutputStream(source)) {
            writeTarEntry(output, "PaxHeaders.X/image.raw", sparseMetadata, (byte) 'x');
            finishTar(output);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("pax-sparse.tar", "tar", "image.raw");
        RuyiImageMaterializer materializer = new RuyiImageMaterializer(4096L, 8192L, 100, 0L);

        IOException failure = assertThrows(IOException.class, () -> materializer.materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertTrue(failure.getMessage().contains("Sparse TAR"));
        assertFalse(Files.exists(artifactDirectory));
    }

    /// Rejects recursive TAR metadata chains before parser recursion can exhaust the stack.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsDeepTarMetadataChain(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("image.tar");
        Files.createDirectories(source.getParent());
        try (OutputStream output = Files.newOutputStream(source)) {
            for (int index = 0; index < 40; index++) {
                writeTarHeader(output, "pax-" + index, 0L, (byte) 'g');
            }
            writeTarEntry(output, "image.raw", "image".getBytes(StandardCharsets.UTF_8));
            finishTar(output);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.tar", "tar", "image.raw");
        RuyiImageMaterializer materializer = new RuyiImageMaterializer(4096L, 8192L, 100, 0L);

        IOException failure = assertThrows(IOException.class, () -> materializer.materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertTrue(failure.getMessage().contains("metadata chain"));
        assertFalse(Files.exists(artifactDirectory));
    }

    /// Rejects materialization when the configured free-space reserve cannot be preserved.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or inspected.
    @Test
    public void rejectsInsufficientReservedSpaceAndCleansStaging(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("image.raw");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "image");

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.raw", null, "image.raw");
        RuyiImageMaterializer materializer = new RuyiImageMaterializer(1024L, 4096L, 10, Long.MAX_VALUE);
        @Unmodifiable List<Path> before;
        try (var children = Files.list(temporaryDirectory)) {
            before = children.sorted().toList();
        }

        assertThrows(IOException.class, () -> materializer.materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        assertFalse(Files.exists(artifactDirectory));
        try (var children = Files.list(temporaryDirectory)) {
            assertEquals(before, children.sorted().toList());
        }
    }

    /// Verifies zip distfiles are extracted into the artifact directory.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesZipDistfile(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "zip image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.zip");
        Files.createDirectories(source.getParent());
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(source))) {
            output.putNextEntry(new ZipEntry("images/image.raw"));
            output.write(content);
            output.closeEntry();
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.zip", null, "images/image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("images").resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Verifies single-partition zip distfiles can recover root entries when default stripping would skip them.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesSinglePartitionZipRootEntryWithStripComponents(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "root zip image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.img.zip");
        Files.createDirectories(source.getParent());
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(source))) {
            output.putNextEntry(new ZipEntry("image.img"));
            output.write(content);
            output.closeEntry();
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.img.zip", null, 1, "image.img");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("image.img").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Detects TAR compression from the final suffix even when the basename contains `.tar`.
    ///
    /// @param fileName archive name used for automatic format detection.
    /// @param compressor compression format, or null for an uncompressed TAR.
    /// @param unpack declared unpack method, or null for automatic detection.
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @ParameterizedTest
    @CsvSource({
            "image.tar,,",
            "board.target.tar,,",
            "image.tar.backup.tar,,",
            "board.target.tar.gz,gzip,",
            "board.target.tar.bz2,bzip2,",
            "board.target.tar.lz4,lz4-framed,",
            "board.target.tar.xz,xz,",
            "board.target.tar.zst,zstd,",
            "IMAGE.TARGET.TAR.XZ,xz,",
            "image.tgz,gzip,",
            "image.tar,,tar.auto",
            "board.target.tar,,tar.auto",
            "image.tar.backup.tar,,tar.auto",
            "board.target.tar.gz,gzip,tar.auto",
            "board.target.tar.bz2,bzip2,tar.auto",
            "board.target.tar.lz4,lz4-framed,tar.auto",
            "board.target.tar.xz,xz,tar.auto",
            "board.target.tar.zst,zstd,tar.auto",
            "IMAGE.TARGET.TAR.XZ,xz,tar.auto",
            "image.tgz,gzip,tar.auto"
    })
    public void materializesTarDistfileByFinalSuffix(
            String fileName, @Nullable String compressor, @Nullable String unpack,
            @TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "tar image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve(fileName);
        Files.createDirectories(source.getParent());
        if (compressor == null) {
            writeTar(source, "images/image.raw", content);
        } else if (compressor.equals("gzip")) {
            try (OutputStream output = new GZIPOutputStream(Files.newOutputStream(source))) {
                writeTar(output, "images/image.raw", content);
            }
        } else {
            writeCompressedTar(source, compressor, "images/image.raw", content);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image(fileName, unpack, "images/image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("images").resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Verifies tar.gz distfiles and strip-components are handled.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesTarGzDistfileWithStripComponents(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "tar gzip image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.tar.gz");
        Files.createDirectories(source.getParent());
        try (GZIPOutputStream output = new GZIPOutputStream(Files.newOutputStream(source))) {
            writeTar(output, "root/images/image.raw", content);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.tar.gz", "tar.gz", 1, "images/image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("images").resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Verifies tar distfiles honor prefixes_to_unpack.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesTarDistfileWithPrefixesToUnpack(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "prefixed tar image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.tar");
        Files.createDirectories(source.getParent());
        try (OutputStream output = Files.newOutputStream(source)) {
            writeTarEntry(output, "root/images/image.raw", content);
            writeTarEntry(output, "root/images-other/other.raw", "ignored".getBytes(StandardCharsets.UTF_8));
            writeTarEntry(output, "root/ignored/other.raw", "ignored".getBytes(StandardCharsets.UTF_8));
            finishTar(output);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.tar", null, 1, List.of("root/images"), "images/image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("images/image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
        assertFalse(Files.exists(artifactDirectory.resolve("images-other/other.raw")));
        assertFalse(Files.exists(artifactDirectory.resolve("ignored/other.raw")));
    }

    /// Verifies tar.xz distfiles are extracted into the artifact directory.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesTarXzDistfile(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "tar xz image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.tar.xz");
        Files.createDirectories(source.getParent());
        writeCompressedTar(source, CompressorStreamFactory.XZ, "images/image.raw", content);

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.tar.xz", null, "images/image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("images").resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Verifies declared tar.bz2 distfiles are extracted into the artifact directory.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesDeclaredTarBz2Distfile(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "tar bzip2 image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.tbz2");
        Files.createDirectories(source.getParent());
        writeCompressedTar(source, CompressorStreamFactory.BZIP2, "images/image.raw", content);

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.tbz2", "tar.bz2", "images/image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("images").resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Verifies tar.zst distfiles are extracted into the artifact directory.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesTarZstDistfile(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "tar zstd image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.tar.zst");
        Files.createDirectories(source.getParent());
        writeCompressedTar(source, CompressorStreamFactory.ZSTANDARD, "images/image.raw", content);

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.tar.zst", null, "images/image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("images").resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Verifies bare xz distfiles are decompressed.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesBareXzDistfile(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "xz image".getBytes(StandardCharsets.UTF_8);
        Path source = temporaryDirectory.resolve("downloads").resolve("image.raw.xz");
        Files.createDirectories(source.getParent());
        try (OutputStream output = compressorOutputStream(Files.newOutputStream(source), CompressorStreamFactory.XZ)) {
            output.write(content);
        }

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.raw.xz", null, "image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Decodes every compressed member and applies the output limit across member boundaries.
    ///
    /// @param suffix distfile compression suffix.
    /// @param compressor compressor factory identifier.
    /// @param directory isolated test directory.
    /// @throws Exception when compression or materialization fails unexpectedly.
    @ParameterizedTest
    @CsvSource({"xz,xz", "bz2,bzip2", "lz4,lz4-framed", "zst,zstd"})
    public void materializesConcatenatedStreams(String suffix, String compressor, @TempDir Path directory) throws Exception {
        byte[] content = "FIRSTSECOND".getBytes(StandardCharsets.UTF_8);
        Path source = directory.resolve("image.raw." + suffix);
        writeConcatenatedStream(source, compressor, content, 5);
        ImageEntry image = image(source.getFileName().toString(), null, "image.raw");
        Path result = new RuyiImageMaterializer().materialize(
                image, List.of(source), directory.resolve("artifacts"), NO_PROGRESS);
        assertArrayEquals(content, Files.readAllBytes(result));

        Path limited = directory.resolve("limited");
        assertThrows(IOException.class, () -> new RuyiImageMaterializer(6L, 1024L, 10, 0L)
                .materialize(image, List.of(source), limited, NO_PROGRESS));
        assertFalse(Files.exists(limited));
    }

    /// Extracts a TAR entry whose data crosses a compressed-member boundary.
    ///
    /// @param suffix distfile compression suffix.
    /// @param compressor compressor factory identifier.
    /// @param directory isolated test directory.
    /// @throws Exception when compression or materialization fails unexpectedly.
    @ParameterizedTest
    @CsvSource({"xz,xz", "bz2,bzip2", "lz4,lz4-framed", "zst,zstd"})
    public void materializesTarAcrossCompressedMembers(String suffix, String compressor, @TempDir Path directory)
            throws Exception {
        byte[] content = "FIRSTSECOND".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        writeTar(tar, "image.raw", content);
        Path source = directory.resolve("image.tar." + suffix);
        writeConcatenatedStream(source, compressor, tar.toByteArray(), 512 + 5);
        Path result = new RuyiImageMaterializer().materialize(
                image(source.getFileName().toString(), null, "image.raw"),
                List.of(source), directory.resolve("artifacts"), NO_PROGRESS);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Writes two independently compressed members that jointly contain the supplied bytes.
    ///
    /// @param source output file.
    /// @param compressor compressor factory identifier.
    /// @param content uncompressed contents.
    /// @param split byte offset of the second member.
    /// @throws Exception when compression or writing fails.
    private static void writeConcatenatedStream(Path source, String compressor, byte[] content, int split) throws Exception {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        for (byte[] member : List.of(Arrays.copyOfRange(content, 0, split), Arrays.copyOfRange(content, split, content.length))) {
            try (OutputStream output = compressorOutputStream(compressed, compressor)) {
                output.write(member);
            }
        }
        Files.write(source, compressed.toByteArray());
    }

    /// Verifies Debian package distfiles are extracted through their data tarball.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void materializesDebDistfile(@TempDir Path temporaryDirectory) throws Exception {
        byte[] content = "deb image".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream dataMember = new ByteArrayOutputStream();
        try (GZIPOutputStream output = new GZIPOutputStream(dataMember)) {
            writeTar(output, "usr/share/images/image.raw", content);
        }

        Path source = temporaryDirectory.resolve("downloads").resolve("image.deb");
        Files.createDirectories(source.getParent());
        writeDeb(source, "data.tar.gz", dataMember.toByteArray());

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.deb", null, "usr/share/images/image.raw");
        Path result = new RuyiImageMaterializer().materialize(image, List.of(source), artifactDirectory, NO_PROGRESS);

        assertEquals(artifactDirectory.resolve("usr/share/images/image.raw").toAbsolutePath().normalize(), result);
        assertArrayEquals(content, Files.readAllBytes(result));
    }

    /// Verifies tar path traversal entries are rejected.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsTarPathTraversal(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("image.tar");
        Files.createDirectories(source.getParent());
        writeTar(source, "../image.raw", new byte[]{1});

        ImageEntry image = image("image.tar", null, "image.raw");

        assertThrows(IOException.class, () -> new RuyiImageMaterializer().materialize(
                image,
                List.of(source),
                temporaryDirectory.resolve("artifacts"),
                NO_PROGRESS));
    }

    /// Verifies invalid Debian package distfiles fail explicitly.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void rejectsInvalidDebArchive(@TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve("image.deb");
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[]{1, 2, 3});

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image("image.deb", null, "image.raw");

        IOException exception = assertThrows(IOException.class, () -> new RuyiImageMaterializer().materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        String message = exception.getMessage();
        assertTrue(message.contains("Debian"), message);
        assertTrue(message.contains(source.toAbsolutePath().normalize().toString()), message);
    }

    /// Rejects unknown methods and `tar.auto` filenames that do not identify TAR archives.
    ///
    /// @param fileName source filename.
    /// @param unpack declared unpack method.
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @ParameterizedTest
    @CsvSource({"image.bin,custom", "image.bin,tar.auto", "image.zip,tar.auto", "image.gz,tar.auto", "image.xz,tar.auto"})
    public void rejectsUnsupportedUnpackMethod(
            String fileName, String unpack, @TempDir Path temporaryDirectory) throws Exception {
        Path source = temporaryDirectory.resolve("downloads").resolve(fileName);
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[]{1, 2, 3});

        Path artifactDirectory = temporaryDirectory.resolve("artifacts");
        ImageEntry image = image(fileName, unpack, fileName);

        IOException exception = assertThrows(IOException.class, () -> new RuyiImageMaterializer().materialize(
                image,
                List.of(source),
                artifactDirectory,
                NO_PROGRESS));
        String message = exception.getMessage();
        assertTrue(message.contains(unpack), message);
        assertTrue(message.contains(fileName), message);
        assertTrue(message.contains(source.toAbsolutePath().normalize().toString()), message);
        assertTrue(message.contains(artifactDirectory.toAbsolutePath().normalize().toString()), message);
    }

    /// Creates a minimal image entry.
    ///
    /// @param distfileName  distfile name.
    /// @param unpack        unpack method.
    /// @param partitionPath partition image path.
    /// @return image entry.
    private static ImageEntry image(String distfileName, @Nullable String unpack, String partitionPath) {
        return image(distfileName, unpack, 0, partitionPath);
    }

    /// Creates a minimal image entry.
    ///
    /// @param distfileName    distfile name.
    /// @param unpack          unpack method.
    /// @param stripComponents archive path components to strip.
    /// @param partitionPath   partition image path.
    /// @return image entry.
    private static ImageEntry image(
            String distfileName,
            @Nullable String unpack,
            int stripComponents,
            String partitionPath) {
        return image(distfileName, unpack, stripComponents, List.of(), partitionPath);
    }

    /// Creates a minimal image entry.
    ///
    /// @param distfileName     distfile name.
    /// @param unpack           unpack method.
    /// @param stripComponents  archive path components to strip.
    /// @param prefixesToUnpack archive path prefixes to extract.
    /// @param partitionPath    partition image path.
    /// @return image entry.
    private static ImageEntry image(
            String distfileName,
            @Nullable String unpack,
            int stripComponents,
            @Unmodifiable List<String> prefixesToUnpack,
            String partitionPath) {
        RuyiDistfile distfile = new RuyiDistfile(
                distfileName,
                List.of(URI.create("https://example.invalid/" + distfileName)),
                null,
                Map.of(),
                false,
                true,
                null,
                stripComponents,
                prefixesToUnpack,
                unpack);
        return new ImageEntry(
                "ruyisdk",
                "board-image",
                "test-board",
                "1.0.0",
                null,
                "board-image/test-board(1.0.0)",
                "Test image",
                "Test Manufacturer",
                "test-board",
                "generic",
                "dd-v1",
                Map.of("disk", partitionPath),
                List.of(distfile),
                StrategySupport.SUPPORTED);
    }

    /// Writes a one-file tar archive.
    ///
    /// @param target    target archive path.
    /// @param entryName archive entry name.
    /// @param content   entry content.
    /// @throws IOException when writing fails.
    private static void writeTar(Path target, String entryName, byte[] content) throws IOException {
        try (OutputStream output = Files.newOutputStream(target)) {
            writeTar(output, entryName, content);
        }
    }

    /// Writes a one-file compressed tar archive.
    ///
    /// @param target         target archive path.
    /// @param compressorName Kala Compress compressor name.
    /// @param entryName      archive entry name.
    /// @param content        entry content.
    /// @throws IOException when writing fails.
    private static void writeCompressedTar(
            Path target,
            String compressorName,
            String entryName,
            byte[] content) throws IOException {
        try (OutputStream output = compressorOutputStream(Files.newOutputStream(target), compressorName)) {
            writeTar(output, entryName, content);
        }
    }

    /// Writes a minimal Debian package archive.
    ///
    /// @param target         target deb path.
    /// @param dataMemberName data tar member name.
    /// @param dataMember     data tar member content.
    /// @throws IOException when writing fails.
    private static void writeDeb(Path target, String dataMemberName, byte @Unmodifiable [] dataMember) throws IOException {
        try (OutputStream output = Files.newOutputStream(target)) {
            output.write("!<arch>\n".getBytes(StandardCharsets.US_ASCII));
            writeArMember(output, "debian-binary", "2.0\n".getBytes(StandardCharsets.US_ASCII));
            writeArMember(output, dataMemberName, dataMember);
        }
    }

    /// Writes one Unix ar member.
    ///
    /// @param output  target stream.
    /// @param name    member name.
    /// @param content member content.
    /// @throws IOException when writing fails.
    private static void writeArMember(
            OutputStream output,
            String name,
            byte @Unmodifiable [] content) throws IOException {
        String header = String.format(
                Locale.ROOT,
                "%-16s%-12d%-6d%-6d%-8s%-10d`\n",
                name + "/",
                0,
                0,
                0,
                "100644",
                content.length);
        output.write(header.getBytes(StandardCharsets.US_ASCII));
        output.write(content);
        if ((content.length & 1) != 0) {
            output.write('\n');
        }
    }

    /// Opens a compressed output stream.
    ///
    /// @param output         backing output stream.
    /// @param compressorName Kala Compress compressor name.
    /// @return compressor output stream.
    /// @throws IOException when the compressor cannot be created.
    private static CompressorOutputStream<?> compressorOutputStream(
            OutputStream output,
            String compressorName) throws IOException {
        try {
            return COMPRESSOR_STREAMS.createCompressorOutputStream(compressorName, output);
        } catch (CompressorException exception) {
            try {
                output.close();
            } catch (IOException suppressed) {
                exception.addSuppressed(suppressed);
            }
            throw new IOException(exception);
        }
    }

    /// Writes a one-file tar archive.
    ///
    /// @param output    target stream.
    /// @param entryName archive entry name.
    /// @param content   entry content.
    /// @throws IOException when writing fails.
    private static void writeTar(OutputStream output, String entryName, byte[] content) throws IOException {
        writeTarEntry(output, entryName, content);
        finishTar(output);
    }

    /// Writes one tar file entry.
    ///
    /// @param output    target stream.
    /// @param entryName archive entry name.
    /// @param content   entry content.
    /// @throws IOException when writing fails.
    private static void writeTarEntry(
            OutputStream output,
            String entryName,
            byte @Unmodifiable [] content) throws IOException {
        writeTarEntry(output, entryName, content, (byte) '0');
    }

    /// Writes one TAR entry with the requested type flag.
    ///
    /// @param output    target stream.
    /// @param entryName archive entry name.
    /// @param content   entry content.
    /// @param typeFlag  TAR entry type flag.
    /// @throws IOException when writing fails.
    private static void writeTarEntry(
            OutputStream output,
            String entryName,
            byte @Unmodifiable [] content,
            byte typeFlag) throws IOException {
        writeTarHeader(output, entryName, content.length, typeFlag);
        output.write(content);
        int padding = (512 - (content.length % 512)) % 512;
        if (padding > 0) {
            output.write(new byte[padding]);
        }
    }

    /// Writes one TAR header record.
    ///
    /// @param output       target stream.
    /// @param entryName    archive entry name.
    /// @param declaredSize declared entry size.
    /// @param typeFlag     TAR entry type flag.
    /// @throws IOException when writing fails.
    private static void writeTarHeader(
            OutputStream output,
            String entryName,
            long declaredSize,
            byte typeFlag) throws IOException {
        output.write(createTarHeader(entryName, declaredSize, typeFlag));
    }

    /// Creates one TAR header record.
    ///
    /// @param entryName    archive entry name.
    /// @param declaredSize declared entry size.
    /// @param typeFlag     TAR entry type flag.
    /// @return mutable TAR header bytes.
    private static byte[] createTarHeader(
            String entryName,
            long declaredSize,
            byte typeFlag) {
        byte[] header = new byte[512];
        byte[] name = entryName.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(name, 0, header, 0, Math.min(name.length, 100));
        writeOctal(header, 100, 8, 0644);
        writeOctal(header, 108, 8, 0);
        writeOctal(header, 116, 8, 0);
        writeOctal(header, 124, 12, declaredSize);
        writeOctal(header, 136, 12, 0);
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        header[156] = typeFlag;
        byte[] magic = "ustar".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, header, 257, magic.length);
        header[263] = '0';
        header[264] = '0';

        long checksum = 0L;
        for (byte value : header) {
            checksum += Byte.toUnsignedInt(value);
        }
        writeOctal(header, 148, 8, checksum);

        return header;
    }

    /// Writes tar end-of-archive blocks.
    ///
    /// @param output target stream.
    /// @throws IOException when writing fails.
    private static void finishTar(OutputStream output) throws IOException {
        output.write(new byte[1024]);
    }

    /// Writes an octal tar header field.
    ///
    /// @param header tar header.
    /// @param offset field offset.
    /// @param length field length.
    /// @param value  numeric value.
    private static void writeOctal(byte[] header, int offset, int length, long value) {
        String text = String.format(Locale.ROOT, "%0" + (length - 1) + "o", value);
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        int start = Math.max(0, bytes.length - (length - 1));
        int count = bytes.length - start;
        System.arraycopy(bytes, start, header, offset + length - 1 - count, count);
        header[offset + length - 1] = 0;
    }
}
