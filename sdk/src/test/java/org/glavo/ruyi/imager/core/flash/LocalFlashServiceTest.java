// Copyright (c) 2026 Glavo
// SPDX-License-Identifier: MPL-2.0

package org.glavo.ruyi.imager.core.flash;

import org.glavo.ruyi.imager.core.OperationResult;
import org.glavo.ruyi.imager.core.ProgressEvent;
import org.glavo.ruyi.imager.core.AppDirectories;
import org.glavo.ruyi.imager.core.ProgressReporter;
import org.glavo.ruyi.imager.core.SdkMessages;
import org.glavo.ruyi.imager.core.StrategySupport;
import org.glavo.ruyi.imager.core.device.BlockDevice;
import org.glavo.ruyi.imager.core.device.BlockDeviceService;
import org.glavo.ruyi.imager.core.fastboot.FastbootDevice;
import org.glavo.ruyi.imager.core.fastboot.FastbootFlashResult;
import org.glavo.ruyi.imager.core.fastboot.FastbootService;
import org.glavo.ruyi.imager.core.fastboot.ProcessFastbootService;
import org.glavo.ruyi.imager.core.image.CacheLock;
import org.glavo.ruyi.imager.core.image.ImageAccess;
import org.glavo.ruyi.imager.core.image.ImageCatalog;
import org.glavo.ruyi.imager.core.image.ImageCatalogService;
import org.glavo.ruyi.imager.core.image.ImageCacheService;
import org.glavo.ruyi.imager.core.image.ImageComponent;
import org.glavo.ruyi.imager.core.image.ImageEntry;
import org.glavo.ruyi.imager.core.image.ImageTarget;
import org.glavo.ruyi.imager.core.image.RuyiImageCatalogService;
import org.glavo.ruyi.imager.core.repo.RuyiRepositoryStore;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// Tests for local flash writes.
@NotNullByDefault
public final class LocalFlashServiceTest {
    /// Progress reporter that ignores progress events.
    private static final ProgressReporter NO_PROGRESS = _ -> {
    };

    /// Writes a local image into a simulated target file.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void flashesLocalImageToSimulatedTarget(@TempDir Path temporaryDirectory) throws Exception {
        byte[] imageBytes = imageBytes(1024);
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, imageBytes);
        Files.write(target, new byte[2048]);

        OperationResult result = flashService(new EmptyImageCatalogService()).flash(
                new FlashRequest(null, image, target(target, 2048, false, false), true),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertArrayEquals(imageBytes, Arrays.copyOf(Files.readAllBytes(target), imageBytes.length));
    }

    /// Rejects empty local and single-file catalog images before preparing or writing a target.
    ///
    /// @param sourceKind local input or catalog provision strategy.
    /// @param verify whether verification was requested.
    /// @param directory isolated fixture directory.
    /// @throws Exception when fixture files cannot be created or read.
    @ParameterizedTest
    @CsvSource({"local,false", "local,true", "dd-v1,false", "fastboot-v1,false"})
    public void refusesEmptyImage(String sourceKind, boolean verify, @TempDir Path directory) throws Exception {
        Path source = Files.createFile(directory.resolve("empty.img"));
        Path targetPath = Files.write(directory.resolve("target.raw"), new byte[]{1, 2, 3});
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);
        CapturingFastbootService fastboot = new CapturingFastbootService();
        AlwaysPreparingBlockDevicePreparer preparer = new AlwaysPreparingBlockDevicePreparer();
        LocalFlashService service = new LocalFlashService(
                new FixedImageCatalogService(source), fastboot, preparer, writer);
        FlashTarget target = sourceKind.equals("fastboot-v1")
                ? FlashTarget.fastbootDevice(new FastbootDevice("test", "test", "fastboot"))
                : FlashTarget.blockDevice(target(targetPath, 3, false, false));
        String expected = "Refusing to write an empty image: " + source.toRealPath();
        if (sourceKind.equals("local")) {
            OperationResult result = service.flash(new FlashRequest(null, source, target, verify), NO_PROGRESS);
            assertFalse(result.success());
            assertEquals(expected, result.message());
        } else {
            ImageEntry image = imageEntry(sourceKind, Map.of("disk", "empty.img"));
            IOException failure = assertThrows(IOException.class,
                    () -> service.flash(new FlashRequest(image, null, target, verify), NO_PROGRESS));
            assertEquals(expected, failure.getMessage());
        }
        assertEquals(0, preparer.calls);
        assertTrue(writer.writeCalls.isEmpty());
        assertTrue(writer.verifyCalls.isEmpty());
        assertTrue(fastboot.calls.isEmpty());
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(targetPath));
    }

    /// Writes a local image through an injected dd image writer.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void usesInjectedDdImageWriter(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1, 2, 3, 4});
        Files.write(target, new byte[16]);
        Path imageAlias = Files.createDirectory(temporaryDirectory.resolve("nested"))
                .resolve("..").resolve(image.getFileName());
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(null, imageAlias, target(target, 16, false, false), true),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(image.toRealPath(), writer.writeSource);
        assertEquals(target, writer.writeTarget);
        assertEquals("Test Target", writer.writeTargetDisplayName);
        assertEquals(4L, writer.writeTotalBytes);
        assertTrue(writer.writeTargetRemovable);
        assertEquals(image.toRealPath(), writer.verifySource);
        assertEquals(target, writer.verifyTarget);
        assertEquals("Test Target", writer.verifyTargetDisplayName);
        assertTrue(writer.verifyTargetRemovable);
    }

    /// Writes a local image through a fake writer without verifying.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when the source fixture cannot be written.
    @Test
    public void skipsVerificationWhenRequested(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1, 2, 3, 4});
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(null, image, target(target, 16, false, false), false),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(1, writer.writeCalls.size());
        assertEquals(0, writer.verifyCalls.size());
        assertEquals(image.toRealPath(), writer.writeCalls.getFirst().source());
        assertEquals(target, writer.writeCalls.getFirst().target());
        assertEquals("Test Target", writer.writeCalls.getFirst().targetDisplayName());
        assertEquals(4L, writer.writeCalls.getFirst().totalBytes());
        assertTrue(writer.writeCalls.getFirst().targetRemovable());
    }

    /// Refuses to write when the selected block target no longer matches a fresh enumeration.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesChangedBlockTargetBeforeWriting(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1, 2, 3, 4});
        Files.write(target, new byte[64]);
        BlockDevice selected = target(target, 32, false, false, false, true, "USB");
        BlockDevice current = target(target, 64, false, false, false, true, "USB");
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new FixedBlockDeviceService(List.of(current)),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(null, image, selected, false),
                NO_PROGRESS);

        assertFalse(result.success());
        assertTrue(result.message().startsWith("Selected target device changed or is no longer available:"));
        assertEquals(0, writer.writeCalls.size());
    }

    /// Reports a failed post-write verification without touching the target file in the writer.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when the source fixture cannot be written.
    @Test
    public void reportsVerificationFailureFromDdWriter(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1, 2, 3, 4});
        CapturingDdImageWriter writer = new CapturingDdImageWriter(false);

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(null, image, target(target, 16, false, false), true),
                NO_PROGRESS);

        assertFalse(result.success());
        assertEquals("Written image failed verification.", result.message());
        assertEquals(1, writer.writeCalls.size());
        assertEquals(1, writer.verifyCalls.size());
        assertEquals(image.toRealPath(), writer.verifyCalls.getFirst().source());
        assertEquals(target, writer.verifyCalls.getFirst().target());
    }

    /// Writes a materialized Ruyi dd-v1 image into a simulated target file.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void flashesRuyiDdImageToSimulatedTarget(@TempDir Path temporaryDirectory) throws Exception {
        byte[] imageBytes = imageBytes(512);
        Path materializedImage = temporaryDirectory.resolve("artifact.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(materializedImage, imageBytes);
        Files.write(target, new byte[1024]);

        ImageEntry image = imageEntry("dd-v1");
        OperationResult result = flashService(new FixedImageCatalogService(materializedImage)).flash(
                new FlashRequest(image, null, target(target, 1024, false, false), true),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertArrayEquals(imageBytes, Arrays.copyOf(Files.readAllBytes(target), imageBytes.length));
    }

    /// Writes a multi-partition Ruyi dd-v1 image into mapped simulated target files.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void flashesMultiPartitionRuyiDdImageToMappedTargets(@TempDir Path temporaryDirectory) throws Exception {
        byte[] bootBytes = imageBytes(128);
        byte[] rootBytes = imageBytes(256);
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Files.write(artifactDirectory.resolve("boot.img"), bootBytes);
        Files.write(artifactDirectory.resolve("root.img"), rootBytes);

        Path bootTarget = temporaryDirectory.resolve("boot-target.raw");
        Path rootTarget = temporaryDirectory.resolve("root-target.raw");
        Files.write(bootTarget, new byte[512]);
        Files.write(rootTarget, new byte[512]);

        ImageEntry image = imageEntry("dd-v1", Map.of("boot", "boot.img", "root", "root.img"));
        OperationResult result = flashService(new FixedImageCatalogService(artifactDirectory)).flash(
                new FlashRequest(image, null, FlashTarget.blockDevices(Map.of(
                        "boot", target(bootTarget, 512, false, false),
                        "root", target(rootTarget, 512, false, false))), true),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertArrayEquals(bootBytes, Arrays.copyOf(Files.readAllBytes(bootTarget), bootBytes.length));
        assertArrayEquals(rootBytes, Arrays.copyOf(Files.readAllBytes(rootTarget), rootBytes.length));
    }

    /// Writes a multi-partition image through a fake writer in partition-map order.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void multiPartitionDdImageUsesFakeWriterInPartitionOrder(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Path boot = artifactDirectory.resolve("boot.img");
        Path root = artifactDirectory.resolve("root.img");
        Files.write(boot, new byte[]{1, 2, 3});
        Files.write(root, new byte[]{4, 5, 6, 7});

        Path bootTarget = temporaryDirectory.resolve("boot-target.raw");
        Path rootTarget = temporaryDirectory.resolve("root-target.raw");
        LinkedHashMap<String, String> partitionMap = new LinkedHashMap<>();
        partitionMap.put("boot", "boot.img");
        partitionMap.put("root", "root.img");
        LinkedHashMap<String, BlockDevice> targetMap = new LinkedHashMap<>();
        targetMap.put("boot", target(bootTarget, 32, false, false));
        targetMap.put("root", target(rootTarget, 32, false, false));
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new FixedImageCatalogService(artifactDirectory),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(
                        imageEntry("dd-v1", Collections.unmodifiableMap(partitionMap)),
                        null,
                        FlashTarget.blockDevices(Collections.unmodifiableMap(targetMap)),
                        true),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(List.of(boot, root), writer.writeCalls.stream().map(DdCall::source).toList());
        assertEquals(List.of(bootTarget, rootTarget), writer.writeCalls.stream().map(DdCall::target).toList());
        assertEquals(
                List.of("Test Target", "Test Target"),
                writer.writeCalls.stream().map(DdCall::targetDisplayName).toList());
        assertEquals(List.of(3L, 4L), writer.writeCalls.stream().map(DdCall::totalBytes).toList());
        assertEquals(List.of(true, true), writer.writeCalls.stream().map(DdCall::targetRemovable).toList());
        assertEquals(List.of(boot, root), writer.verifyCalls.stream().map(DdCall::source).toList());
    }

    /// Accepts partition symlinks within the artifact directory and refuses those escaping it.
    ///
    /// @param singleFile whether materialization returns the file rather than its parent directory.
    /// @param escapes whether the link points outside the artifact directory.
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    public void validatesMaterializedPartitionSymlinks(
            boolean singleFile, boolean escapes, @TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Path linkedImage = (escapes ? temporaryDirectory : artifactDirectory).resolve("payload.img");
        Files.write(linkedImage, new byte[]{1, 2, 3});
        Path symlink = artifactDirectory.resolve("boot.img");
        try {
            Files.createSymbolicLink(symlink, linkedImage);
        } catch (IOException | SecurityException | UnsupportedOperationException exception) {
            assumeTrue(false, "Symbolic links are not available: " + exception);
        }

        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(target, new byte[32]);
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);
        ImageEntry image = imageEntry("dd-v1", Map.of("boot", "boot.img"));

        LocalFlashService service = new LocalFlashService(
                new FixedImageCatalogService(singleFile ? symlink : artifactDirectory) {
                    /// Triggers cache-aware delegation while preserving the callback's artifact boundary.
                    @Override
                    public Path cacheDirectory() {
                        return temporaryDirectory;
                    }
                },
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer);
        FlashRequest request = new FlashRequest(
                image, null, FlashTarget.blockDevice(target(target, 32, false, false)), false);
        if (escapes) {
            IOException exception = assertThrows(IOException.class, () -> service.flash(request, NO_PROGRESS));
            assertEquals("Partition path escapes artifact directory: boot.img", exception.getMessage());
            assertTrue(writer.writeCalls.isEmpty());
        } else {
            OperationResult result = service.flash(request, NO_PROGRESS);
            assertTrue(result.success(), result.message());
            assertEquals(1, writer.writeCalls.size());
            assertEquals(linkedImage.toRealPath(), writer.writeSource);
        }
    }

    /// Refuses a multi-partition Ruyi dd-v1 image when only a single block target is provided.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesMultiPartitionRuyiDdImageWithoutMappedTargets(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Files.write(artifactDirectory.resolve("boot.img"), new byte[]{1});
        Files.write(artifactDirectory.resolve("root.img"), new byte[]{2});

        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(target, new byte[16]);

        ImageEntry image = imageEntry("dd-v1", Map.of("boot", "boot.img", "root", "root.img"));
        OperationResult result = new LocalFlashService(new FixedImageCatalogService(artifactDirectory)).flash(
                new FlashRequest(image, null, target(target, 16, false, false), false),
                NO_PROGRESS);

        assertFalse(result.success());
    }

    /// Refuses a partition target assigned to an unknown partition before invoking the writer.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesUnknownPartitionTargetBeforeWriting(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Files.write(artifactDirectory.resolve("boot.img"), new byte[]{1});
        ImageEntry image = imageEntry("dd-v1", Map.of("boot", "boot.img"));
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new FixedImageCatalogService(artifactDirectory),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(
                        image,
                        null,
                        FlashTarget.blockDevices(Map.of(
                                "boot", target(temporaryDirectory.resolve("boot.raw"), 8, false, false),
                                "root", target(temporaryDirectory.resolve("root.raw"), 8, false, false))),
                        false),
                NO_PROGRESS);

        assertFalse(result.success());
        assertEquals("Partition target was provided for an unknown partition: root", result.message());
        assertEquals(0, writer.writeCalls.size());
    }

    /// Refuses a missing partition target before invoking the writer.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesMissingPartitionTargetBeforeWriting(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Files.write(artifactDirectory.resolve("boot.img"), new byte[]{1});
        Files.write(artifactDirectory.resolve("root.img"), new byte[]{2});
        ImageEntry image = imageEntry("dd-v1", Map.of("boot", "boot.img", "root", "root.img"));
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new FixedImageCatalogService(artifactDirectory),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(
                        image,
                        null,
                        FlashTarget.blockDevices(Map.of(
                                "boot", target(temporaryDirectory.resolve("boot.raw"), 8, false, false))),
                        false),
                NO_PROGRESS);

        assertFalse(result.success());
        assertEquals("Missing target device for partition: root", result.message());
        assertEquals(0, writer.writeCalls.size());
    }

    /// Refuses duplicate partition target paths before invoking the writer.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesDuplicatePartitionTargetBeforeWriting(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Files.write(artifactDirectory.resolve("boot.img"), new byte[]{1});
        Files.write(artifactDirectory.resolve("root.img"), new byte[]{2});
        ImageEntry image = imageEntry("dd-v1", Map.of("boot", "boot.img", "root", "root.img"));
        Path duplicatedTarget = temporaryDirectory.resolve("shared.raw");
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new FixedImageCatalogService(artifactDirectory),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(
                        image,
                        null,
                        FlashTarget.blockDevices(Map.of(
                                "boot", target(duplicatedTarget, 8, false, false),
                                "root", target(duplicatedTarget, 8, false, false))),
                        false),
                NO_PROGRESS);

        assertFalse(result.success());
        assertTrue(result.message().startsWith("Partition target is assigned more than once:"));
        assertEquals(0, writer.writeCalls.size());
    }

    /// Flashes a materialized Ruyi fastboot image through a fastboot backend.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void flashesRuyiFastbootImageWithMaterializedPartitions(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Path boot = artifactDirectory.resolve("boot.ext4");
        Path root = artifactDirectory.resolve("root.ext4");
        Files.write(boot, new byte[]{1, 2, 3});
        Files.write(root, new byte[]{4, 5, 6});

        ImageEntry image = imageEntry("fastboot-v1", Map.of("boot", "boot.ext4", "root", "root.ext4"));
        CapturingFastbootService fastboot = new CapturingFastbootService();
        FastbootDevice device = new FastbootDevice("test-fastboot", "test-fastboot", "fastboot");

        OperationResult result = new LocalFlashService(
                new FixedImageCatalogService(artifactDirectory),
                fastboot).flash(
                new FlashRequest(image, null, FlashTarget.fastbootDevice(device), false),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals("fastboot-v1", fastboot.strategy);
        assertEquals(device, fastboot.device);
        assertEquals(boot, fastboot.partitions.get("boot"));
        assertEquals(root, fastboot.partitions.get("root"));
    }

    /// Rejects invalid K3 optional inputs before invoking the fastboot backend.
    ///
    /// @param imageKey optional image key to invalidate.
    /// @param empty whether the file is empty rather than missing.
    /// @param directory isolated fixture directory.
    /// @throws Exception when fixture files cannot be created or read.
    @ParameterizedTest
    @CsvSource({"uboot_stage,false", "uboot_stage,true", "bootinfo_mtd,false", "bootinfo_mtd,true"})
    public void preflightsSpacemitK3OptionalFiles(String imageKey, boolean empty, @TempDir Path directory) throws Exception {
        Map<String, String> partitions = new LinkedHashMap<>();
        for (String key : List.of("gpt", "env", "bootinfo", "fsbl", "esos", "opensbi", "uboot", "esp",
                "bootfs", "rootfs", "mtd", "bootinfo_mtd", "uboot_stage")) {
            String fileName = key + ".img";
            partitions.put(key, fileName);
            if (!key.equals(imageKey)) {
                Files.write(directory.resolve(fileName), new byte[]{1});
            } else if (empty) {
                Files.createFile(directory.resolve(fileName));
            }
        }
        CapturingFastbootService fastboot = new CapturingFastbootService();
        LocalFlashService service = new LocalFlashService(new FixedImageCatalogService(directory), fastboot);
        FlashRequest request = new FlashRequest(imageEntry("spacemit-k3-v1", Map.copyOf(partitions)), null,
                FlashTarget.fastbootDevice(new FastbootDevice("abc123", "abc123", "fastboot")), false);
        assertThrows(IOException.class, () -> service.flash(request, NO_PROGRESS));
        assertTrue(fastboot.calls.isEmpty());
    }

    /// Flashes a fastboot image combo by preserving each component strategy.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void flashesFastbootImageComboWithComponentStrategies(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Path uboot = artifactDirectory.resolve("u-boot-with-spl.bin");
        Path boot = artifactDirectory.resolve("boot.ext4");
        Path root = artifactDirectory.resolve("root.ext4");
        Files.write(uboot, new byte[]{1});
        Files.write(boot, new byte[]{2});
        Files.write(root, new byte[]{3});

        LinkedHashMap<String, String> ubootPartitions = new LinkedHashMap<>();
        ubootPartitions.put("uboot", "u-boot-with-spl.bin");
        LinkedHashMap<String, String> systemPartitions = new LinkedHashMap<>();
        systemPartitions.put("boot", "boot.ext4");
        systemPartitions.put("root", "root.ext4");
        LinkedHashMap<String, String> combinedPartitions = new LinkedHashMap<>();
        combinedPartitions.putAll(ubootPartitions);
        combinedPartitions.putAll(systemPartitions);

        ImageEntry image = new ImageEntry(
                "ruyisdk",
                "image-combo",
                "revyos-sipeed-lpi4a@8g",
                "0.20251226.0",
                null,
                "image-combo/revyos-sipeed-lpi4a@8g(0.20251226.0)",
                "RevyOS for Sipeed LicheePi 4A (8G RAM)",
                List.of(new ImageTarget("Sipeed", "sipeed-lpi4a", "8g")),
                "fastboot-v1(lpi4a-uboot)",
                combinedPartitions,
                List.of(),
                StrategySupport.SUPPORTED,
                List.of(
                        new ImageComponent(
                                "board-image",
                                "uboot-revyos-sipeed-lpi4a-8g",
                                "0.20251226.0",
                                "board-image/uboot-revyos-sipeed-lpi4a-8g(0.20251226.0)",
                                "fastboot-v1(lpi4a-uboot)",
                                ubootPartitions,
                                List.of()),
                        new ImageComponent(
                                "board-image",
                                "revyos-sipeed-lpi4a",
                                "0.20251226.0",
                                "board-image/revyos-sipeed-lpi4a(0.20251226.0)",
                                "fastboot-v1",
                                systemPartitions,
                                List.of())));
        CapturingFastbootService fastboot = new CapturingFastbootService();
        FastbootDevice device = new FastbootDevice("test-fastboot", "test-fastboot", "fastboot");

        OperationResult result = new LocalFlashService(
                new FixedImageCatalogService(artifactDirectory),
                fastboot).flash(
                new FlashRequest(image, null, FlashTarget.fastbootDevice(device), false),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(2, fastboot.calls.size());
        assertEquals("fastboot-v1(lpi4a-uboot)", fastboot.calls.get(0).strategy());
        assertEquals(device, fastboot.calls.get(0).device());
        assertEquals(Map.of("uboot", uboot), fastboot.calls.get(0).partitions());
        assertEquals("fastboot-v1", fastboot.calls.get(1).strategy());
        assertEquals("new456", fastboot.calls.get(1).device().serial());
        assertEquals(boot, fastboot.calls.get(1).partitions().get("boot"));
        assertEquals(root, fastboot.calls.get(1).partitions().get("root"));
    }

    /// Rejects invalid later components before either backend receives a write request.
    ///
    /// @param firstStrategy strategy of the valid first component.
    /// @param secondStrategy strategy of the invalid second component.
    /// @param secondPath second component path, or `empty` for a missing partition map.
    /// @param pathFailure whether preflight is expected to throw an I/O exception.
    /// @param directory isolated fixture directory.
    /// @throws Exception when fixture files cannot be created or read.
    @ParameterizedTest
    @CsvSource({
            "fastboot-v1, fastboot-v1, missing.img, true",
            "fastboot-v1, fastboot-v1, ../outside.img, true",
            "fastboot-v1, fastboot-v1, empty, true",
            "fastboot-v1, fastboot-v1, empty.img, true",
            "dd-v1, dd-v1, empty.img, true",
            "fastboot-v1, fastboot-v1(lpi4a-uboot), second.img, false",
            "fastboot-v1, spacemit-k1-v1, second.img, false",
            "fastboot-v1, spacemit-k3-v1, second.img, false",
            "fastboot-v1, unknown-v1, second.img, false",
            "fastboot-v1, dd-v1, second.img, false",
            "dd-v1, fastboot-v1, second.img, false"
    })
    public void preflightsAllComboComponents(
            String firstStrategy, String secondStrategy, String secondPath, boolean pathFailure,
            @TempDir Path directory) throws Exception {
        Path artifact = Files.createDirectories(directory.resolve("artifact"));
        Files.write(artifact.resolve("first.img"), new byte[]{1});
        Files.write(artifact.resolve("second.img"), new byte[]{2});
        Files.createFile(artifact.resolve("empty.img"));
        Files.write(directory.resolve("outside.img"), new byte[]{3});
        @Unmodifiable Map<String, String> firstPartitions = Map.of("first", "first.img");
        @Unmodifiable Map<String, String> secondPartitions = secondPath.equals("empty")
                ? Map.of() : Map.of("second", secondPath);
        LinkedHashMap<String, String> combined = new LinkedHashMap<>(firstPartitions);
        combined.putAll(secondPartitions);
        ImageEntry image = new ImageEntry(
                "ruyisdk", "image-combo", "test-combo", "1.0.0", null,
                "image-combo/test-combo(1.0.0)", "Test combo", List.of(new ImageTarget("Test", "test", "default")),
                firstStrategy, combined, List.of(), StrategySupport.SUPPORTED,
                List.of(
                        new ImageComponent("board-image", "first", "1.0.0", "board-image/first(1.0.0)",
                                firstStrategy, firstPartitions, List.of()),
                        new ImageComponent("board-image", "second", "1.0.0", "board-image/second(1.0.0)",
                                secondStrategy, secondPartitions, List.of())));
        CapturingFastbootService fastboot = new CapturingFastbootService();
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);
        LocalFlashService service = new LocalFlashService(
                new FixedImageCatalogService(artifact), fastboot, BlockDevicePreparer.none(), writer);
        FastbootDevice device = new FastbootDevice("test-fastboot", "test-fastboot", "fastboot");
        Path blockTarget = Files.write(directory.resolve("target.raw"), new byte[16]);
        Path secondBlockTarget = Files.write(directory.resolve("second-target.raw"), new byte[16]);
        FlashTarget target = firstStrategy.equals("dd-v1")
                ? FlashTarget.blockDevices(Map.of(
                        "first", target(blockTarget, 16, false, false),
                        "second", target(secondBlockTarget, 16, false, false)))
                : FlashTarget.fastbootDevice(device);
        FlashRequest request = new FlashRequest(image, null, target, false);

        if (pathFailure) {
            assertThrows(IOException.class, () -> service.flash(request, NO_PROGRESS));
        } else {
            OperationResult result = service.flash(request, NO_PROGRESS);
            assertFalse(result.success(), result.message());
            String expectedDetail = switch (secondStrategy) {
                case "fastboot-v1(lpi4a-uboot)" -> "uboot";
                case "spacemit-k1-v1", "spacemit-k3-v1" -> "gpt";
                default -> secondStrategy;
            };
            assertTrue(result.message().contains(expectedDetail), result.message());
        }
        assertTrue(fastboot.calls.isEmpty(), "No component may be flashed before all components pass preflight");
        assertTrue(writer.writeCalls.isEmpty());
    }

    /// Refuses to flash fastboot images to block device targets.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesFastbootImageWithBlockTarget(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Files.write(artifactDirectory.resolve("boot.ext4"), new byte[]{1});
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(target, new byte[8]);

        ImageEntry image = imageEntry("fastboot-v1", Map.of("boot", "boot.ext4"));
        OperationResult result = new LocalFlashService(new FixedImageCatalogService(artifactDirectory)).flash(
                new FlashRequest(image, null, target(target, 8, false, false), false),
                NO_PROGRESS);

        assertFalse(result.success());
    }

    /// Refuses to write to a target marked as a system disk.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesSystemTarget(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1});
        Files.write(target, new byte[8]);

        OperationResult result = new LocalFlashService(new EmptyImageCatalogService()).flash(
                new FlashRequest(null, image, target(target, 8, true, false), false),
                NO_PROGRESS);

        assertFalse(result.success());
    }

    /// Refuses to write to a target marked read-only.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesReadOnlyTarget(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1});
        Files.write(target, new byte[8]);

        OperationResult result = new LocalFlashService(new EmptyImageCatalogService()).flash(
                new FlashRequest(null, image, target(target, 8, false, true), false),
                NO_PROGRESS);

        assertFalse(result.success());
    }

    /// Refuses to write to a target marked non-removable.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesNonRemovableTarget(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1});
        Files.write(target, new byte[8]);
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(null, image, target(target, 8, false, false, false, false), false),
                NO_PROGRESS);

        assertFalse(result.success());
        assertEquals("Refusing to write to a non-removable device.", result.message());
        assertEquals(0, writer.writeCalls.size());
    }

    /// Refuses a real block-device target whose size is unknown.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesUnknownSizeRealTarget(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1});
        Files.write(target, new byte[8]);
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(null, image, target(target, 0, false, false, false, true, "USB"), false),
                NO_PROGRESS);

        assertFalse(result.success());
        assertEquals("Refusing to write to a real block device with unknown size.", result.message());
        assertEquals(0, writer.writeCalls.size());
    }

    /// Allows unknown-size file-backed targets used by tests and simulations.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void allowsUnknownSizeFileTarget(@TempDir Path temporaryDirectory) throws Exception {
        byte[] imageBytes = new byte[]{1, 2, 3, 4};
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, imageBytes);
        Files.write(target, new byte[8]);

        OperationResult result = flashService(new EmptyImageCatalogService()).flash(
                new FlashRequest(null, image, target(target, 0, false, false), false),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertArrayEquals(imageBytes, Arrays.copyOf(Files.readAllBytes(target), imageBytes.length));
    }

    /// Refuses to write to a target with mounted volumes.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesMountedTarget(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1});
        Files.write(target, new byte[8]);

        OperationResult result = new LocalFlashService(new EmptyImageCatalogService()).flash(
                new FlashRequest(null, image, new BlockDevice(
                        "test",
                        "Test Target",
                        target,
                        8L,
                        true,
                        false,
                        true,
                        false,
                        "Test",
                        "file",
                        List.of("/mnt/test")), false),
                NO_PROGRESS);

        assertFalse(result.success());
        assertEquals("Refusing to write to a mounted device: /mnt/test", result.message());
    }

    /// Prepares a mounted target before writing when the preparer clears the mount state.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void preparesMountedTargetBeforeWriting(@TempDir Path temporaryDirectory) throws Exception {
        byte[] imageBytes = imageBytes(16);
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, imageBytes);
        Files.write(target, new byte[32]);
        FixedBlockDevicePreparer preparer = new FixedBlockDevicePreparer(true);

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                preparer,
                new CopyingDdImageWriter()).flash(
                new FlashRequest(null, image, target(target, 32, false, true, false), true),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(1, preparer.calls);
        assertArrayEquals(imageBytes, Arrays.copyOf(Files.readAllBytes(target), imageBytes.length));
    }

    /// Prepares an unmounted target when the platform preparer still requires preparation.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written or read.
    @Test
    public void preparesUnmountedTargetWhenPreparerRequests(@TempDir Path temporaryDirectory) throws Exception {
        byte[] imageBytes = imageBytes(16);
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, imageBytes);
        Files.write(target, new byte[32]);
        AlwaysPreparingBlockDevicePreparer preparer = new AlwaysPreparingBlockDevicePreparer();

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                preparer,
                new CopyingDdImageWriter()).flash(
                new FlashRequest(null, image, target(target, 32, false, false, false), false),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(1, preparer.calls);
        assertArrayEquals(imageBytes, Arrays.copyOf(Files.readAllBytes(target), imageBytes.length));
    }

    /// Reports the prepare stage as complete when no platform preparation is required.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void reportsPrepareCompleteWhenPreparationIsSkipped(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1, 2, 3, 4});
        Files.write(target, new byte[32]);
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true);
        ArrayList<ProgressEvent> events = new ArrayList<>();

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                writer).flash(
                new FlashRequest(null, image, target(target, 32, false, false, false), true),
                events::add);

        assertTrue(result.success(), result.message());
        assertEquals(1, writer.writeCalls.size());
        assertEquals(1, writer.verifyCalls.size());
        assertEquals("prepare", events.getFirst().stage());
        assertEquals(1L, events.getFirst().currentBytes());
        assertEquals(1L, events.getFirst().totalBytes());
    }

    /// Lets the dd writer handle mounted targets without invoking the block-device preparer.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void mountedTargetCapableDdWriterSkipsBlockDevicePreparer(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1, 2, 3, 4});
        Files.write(target, new byte[32]);
        AlwaysPreparingBlockDevicePreparer preparer = new AlwaysPreparingBlockDevicePreparer();
        CapturingDdImageWriter writer = new CapturingDdImageWriter(true, true);
        ArrayList<ProgressEvent> events = new ArrayList<>();

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                preparer,
                writer).flash(
                new FlashRequest(null, image, target(target, 32, false, true, false), true),
                events::add);

        assertTrue(result.success(), result.message());
        assertEquals(0, preparer.calls);
        assertEquals(1, writer.writeCalls.size());
        assertEquals(1, writer.verifyCalls.size());
        assertTrue(events.stream().anyMatch(event ->
                "prepare".equals(event.stage())
                        && event.currentBytes() == 1L
                        && event.totalBytes() == 1L));
    }

    /// Refuses a mounted target when preparation leaves it mounted.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesMountedTargetWhenPreparationLeavesMounted(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[]{1});
        Files.write(target, new byte[8]);
        FixedBlockDevicePreparer preparer = new FixedBlockDevicePreparer(false);

        OperationResult result = new LocalFlashService(
                new EmptyImageCatalogService(),
                new CapturingFastbootService(),
                preparer).flash(
                new FlashRequest(null, image, target(target, 8, false, true, false), false),
                NO_PROGRESS);

        assertFalse(result.success());
        assertEquals(1, preparer.calls);
    }

    /// Refuses an image that is larger than the target.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesOversizedImage(@TempDir Path temporaryDirectory) throws Exception {
        Path image = temporaryDirectory.resolve("image.raw");
        Path target = temporaryDirectory.resolve("target.raw");
        Files.write(image, new byte[16]);
        Files.write(target, new byte[8]);

        OperationResult result = new LocalFlashService(new EmptyImageCatalogService()).flash(
                new FlashRequest(null, image, target(target, 8, false, false), false),
                NO_PROGRESS);

        assertFalse(result.success());
    }

    /// Creates deterministic image bytes.
    ///
    /// @param size byte count.
    /// @return image bytes.
    private static byte[] imageBytes(int size) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        return bytes;
    }

    /// Creates a flash service with an in-process test dd writer.
    ///
    /// @param images image catalog service.
    /// @return test flash service.
    private static LocalFlashService flashService(ImageCatalogService images) {
        return new LocalFlashService(
                images,
                new CapturingFastbootService(),
                BlockDevicePreparer.none(),
                new CopyingDdImageWriter());
    }

    /// Creates a test target device.
    ///
    /// @param path target path.
    /// @param sizeBytes target size.
    /// @param system whether target is a system disk.
    /// @param readOnly whether target is read-only.
    /// @return target device.
    private static BlockDevice target(Path path, long sizeBytes, boolean system, boolean readOnly) {
        return target(path, sizeBytes, system, false, readOnly);
    }

    /// Creates a test target device.
    ///
    /// @param path target path.
    /// @param sizeBytes target size.
    /// @param system whether target is a system disk.
    /// @param mounted whether target has mounted volumes.
    /// @param readOnly whether target is read-only.
    /// @return target device.
    private static BlockDevice target(
            Path path,
            long sizeBytes,
            boolean system,
            boolean mounted,
            boolean readOnly) {
        return target(path, sizeBytes, system, mounted, readOnly, true);
    }

    /// Creates a test target device.
    ///
    /// @param path target path.
    /// @param sizeBytes target size.
    /// @param system whether target is a system disk.
    /// @param mounted whether target has mounted volumes.
    /// @param readOnly whether target is read-only.
    /// @param removable whether target is removable.
    /// @return target device.
    private static BlockDevice target(
            Path path,
            long sizeBytes,
            boolean system,
            boolean mounted,
            boolean readOnly,
            boolean removable) {
        return target(path, sizeBytes, system, mounted, readOnly, removable, "file");
    }

    /// Creates a test target device.
    ///
    /// @param path target path.
    /// @param sizeBytes target size.
    /// @param system whether target is a system disk.
    /// @param mounted whether target has mounted volumes.
    /// @param readOnly whether target is read-only.
    /// @param removable whether target is removable.
    /// @param busType target bus type.
    /// @return target device.
    private static BlockDevice target(
            Path path,
            long sizeBytes,
            boolean system,
            boolean mounted,
            boolean readOnly,
            boolean removable,
            @Nullable String busType) {
        return new BlockDevice("test", "Test Target", path, sizeBytes, removable, system, mounted, readOnly, "Test", busType);
    }

    /// Returns test target metadata with mount state cleared.
    ///
    /// @param target original target metadata.
    /// @return unmounted target metadata.
    private static BlockDevice unmounted(BlockDevice target) {
        return new BlockDevice(
                target.id(),
                target.displayName(),
                target.path(),
                target.sizeBytes(),
                target.removable(),
                target.system(),
                false,
                target.readOnly(),
                target.model(),
                target.busType(),
                target.hardwareId(),
                target.mountPoints());
    }

    /// Creates a test image entry.
    ///
    /// @param strategy provision strategy.
    /// @return test image entry.
    private static ImageEntry imageEntry(String strategy) {
        return imageEntry(strategy, Map.of("disk", "artifact.raw"));
    }

    /// Creates a test image entry.
    ///
    /// @param strategy provision strategy.
    /// @param partitionMap partition map.
    /// @return test image entry.
    private static ImageEntry imageEntry(String strategy, @Unmodifiable Map<String, String> partitionMap) {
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
                strategy,
                partitionMap,
                List.of(),
                StrategySupport.SUPPORTED);
    }

    /// Block-device service returning fixed test devices.
    @NotNullByDefault
    private static final class FixedBlockDeviceService implements BlockDeviceService {
        /// Fixed block-device list.
        private final @Unmodifiable List<BlockDevice> devices;

        /// Creates the fixed service.
        ///
        /// @param devices fixed devices.
        private FixedBlockDeviceService(@Unmodifiable List<BlockDevice> devices) {
            this.devices = List.copyOf(devices);
        }

        /// Lists the fixed devices.
        ///
        /// @return fixed devices.
        @Override
        public @Unmodifiable List<BlockDevice> listDevices() {
            return devices;
        }
    }

    /// Fastboot service that captures flash requests.
    @NotNullByDefault
    private static final class CapturingFastbootService implements FastbootService {
        /// Captured strategy.
        private @Nullable String strategy;

        /// Captured partition map.
        private @Unmodifiable Map<String, Path> partitions = Map.of();

        /// Captured device.
        private @Nullable FastbootDevice device;

        /// Captured flash calls.
        private final ArrayList<FastbootCall> calls = new ArrayList<>();

        /// Lists no devices.
        ///
        /// @return empty fastboot device list.
        @Override
        public @Unmodifiable List<FastbootDevice> listDevices() {
            return List.of();
        }

        /// Captures one fastboot flash request.
        ///
        /// @param strategy Ruyi provision strategy.
        /// @param partitions materialized partition images keyed by target partition name.
        /// @param device target fastboot device.
        /// @param reporter progress reporter.
        /// @return success result.
        @Override
        public FastbootFlashResult flash(
                String strategy,
                @Unmodifiable Map<String, Path> partitions,
                FastbootDevice device,
                ProgressReporter reporter) {
            this.strategy = strategy;
            this.partitions = Map.copyOf(partitions);
            this.device = device;
            this.calls.add(new FastbootCall(strategy, Map.copyOf(partitions), device));
            FastbootDevice currentDevice = "fastboot-v1(lpi4a-uboot)".equals(strategy)
                    ? new FastbootDevice("new456", "new456", "fastboot")
                    : device;
            return new FastbootFlashResult(OperationResult.success("Fastboot complete."), currentDevice);
        }
    }

    /// Captured fastboot flash call.
    ///
    /// @param strategy Ruyi provision strategy.
    /// @param partitions materialized partition images keyed by target partition name.
    /// @param device target fastboot device.
    @NotNullByDefault
    private record FastbootCall(
            String strategy,
            @Unmodifiable Map<String, Path> partitions,
            FastbootDevice device) {
    }

    /// Test preparer that can optionally clear mount state.
    @NotNullByDefault
    private static final class FixedBlockDevicePreparer implements BlockDevicePreparer {
        /// Whether this preparer should return an unmounted target.
        private final boolean clearMounted;

        /// Number of prepare calls.
        private int calls;

        /// Creates a fixed block-device preparer.
        ///
        /// @param clearMounted whether this preparer should return an unmounted target.
        private FixedBlockDevicePreparer(boolean clearMounted) {
            this.clearMounted = clearMounted;
        }

        /// Prepares one target for the test.
        ///
        /// @param target target block device.
        /// @param reporter progress reporter.
        /// @return original or unmounted target metadata.
        @Override
        public BlockDevice prepare(BlockDevice target, ProgressReporter reporter) {
            calls++;
            return clearMounted ? unmounted(target) : target;
        }

        /// Returns whether this test preparer accepts mounted targets.
        ///
        /// @param target target block device.
        /// @return always true.
        @Override
        public boolean canPrepareMounted(BlockDevice target) {
            return true;
        }
    }

    /// Test preparer that requests preparation for every target.
    @NotNullByDefault
    private static final class AlwaysPreparingBlockDevicePreparer implements BlockDevicePreparer {
        /// Number of prepare calls.
        private int calls;

        /// Always requests target preparation.
        ///
        /// @param target target block device.
        /// @return always true.
        @Override
        public boolean shouldPrepare(BlockDevice target) {
            return true;
        }

        /// Captures one preparation request and returns the original target.
        ///
        /// @param target target block device.
        /// @param reporter progress reporter.
        /// @return original target.
        @Override
        public BlockDevice prepare(BlockDevice target, ProgressReporter reporter) {
            calls++;
            return target;
        }
    }

    /// Test dd image writer that captures write and verification calls.
    @NotNullByDefault
    private static final class CapturingDdImageWriter implements DdImageWriter {
        /// Verification result returned by this writer.
        private final boolean verifyResult;

        /// Whether this writer accepts mounted targets.
        private final boolean mountedTargetSupport;

        /// Captured write calls.
        private final ArrayList<DdCall> writeCalls = new ArrayList<>();

        /// Captured verification calls.
        private final ArrayList<DdCall> verifyCalls = new ArrayList<>();

        /// Captured write source.
        private @Nullable Path writeSource;

        /// Captured write target.
        private @Nullable Path writeTarget;

        /// Captured write target display name.
        private @Nullable String writeTargetDisplayName;

        /// Captured write byte count.
        private long writeTotalBytes;

        /// Captured write target removable flag.
        private boolean writeTargetRemovable;

        /// Captured verification source.
        private @Nullable Path verifySource;

        /// Captured verification target.
        private @Nullable Path verifyTarget;

        /// Captured verification target display name.
        private @Nullable String verifyTargetDisplayName;

        /// Captured verification target removable flag.
        private boolean verifyTargetRemovable;

        /// Creates the capturing writer.
        ///
        /// @param verifyResult verification result returned by this writer.
        private CapturingDdImageWriter(boolean verifyResult) {
            this(verifyResult, false);
        }

        /// Creates the capturing writer.
        ///
        /// @param verifyResult verification result returned by this writer.
        /// @param mountedTargetSupport whether this writer accepts mounted targets.
        private CapturingDdImageWriter(boolean verifyResult, boolean mountedTargetSupport) {
            this.verifyResult = verifyResult;
            this.mountedTargetSupport = mountedTargetSupport;
        }

        /// Returns whether this writer accepts mounted targets.
        ///
        /// @param target target block device.
        /// @return configured mounted target support.
        @Override
        public boolean canWriteMountedTarget(BlockDevice target) {
            return mountedTargetSupport;
        }

        /// Captures one block-image write.
        ///
        /// @param source source image path.
        /// @param target selected target block device.
        /// @param totalBytes source size.
        /// @param message progress message.
        /// @param reporter progress reporter.
        @Override
        public void write(
                Path source,
                BlockDevice target,
                long totalBytes,
                String message,
                ProgressReporter reporter) {
            this.writeSource = source;
            this.writeTarget = target.path();
            this.writeTargetDisplayName = target.displayName();
            this.writeTotalBytes = totalBytes;
            this.writeTargetRemovable = target.removable();
            this.writeCalls.add(new DdCall(
                    source,
                    target.path(),
                    target.displayName(),
                    totalBytes,
                    target.removable(),
                    message));
        }

        /// Captures one block-image verification.
        ///
        /// @param source source image path.
        /// @param target selected target block device.
        /// @param totalBytes source size.
        /// @param message progress message.
        /// @param reporter progress reporter.
        /// @return configured verification result.
        @Override
        public boolean verify(
                Path source,
                BlockDevice target,
                long totalBytes,
                String message,
                ProgressReporter reporter) {
            this.verifySource = source;
            this.verifyTarget = target.path();
            this.verifyTargetDisplayName = target.displayName();
            this.verifyTargetRemovable = target.removable();
            this.verifyCalls.add(new DdCall(
                    source,
                    target.path(),
                    target.displayName(),
                    totalBytes,
                    target.removable(),
                    message));
            return verifyResult;
        }
    }

    /// Captured dd writer call.
    ///
    /// @param source source image path.
    /// @param target target path.
    /// @param targetDisplayName human-readable target display name.
    /// @param totalBytes source size.
    /// @param targetRemovable whether the target was identified as removable.
    /// @param message progress message.
    @NotNullByDefault
    private record DdCall(
            Path source,
            Path target,
            String targetDisplayName,
            long totalBytes,
            boolean targetRemovable,
            String message) {
    }

    /// Test dd writer that copies bytes inside the JVM.
    @NotNullByDefault
    private static final class CopyingDdImageWriter implements DdImageWriter {
        /// Writes source bytes to the target without truncating the target.
        ///
        /// @param source source image path.
        /// @param target selected target block device.
        /// @param totalBytes source size.
        /// @param message progress message.
        /// @param reporter progress reporter.
        /// @throws IOException when files cannot be read or written.
        @Override
        public void write(
                Path source,
                BlockDevice target,
                long totalBytes,
                String message,
                ProgressReporter reporter) throws IOException {
            try (FileChannel input = FileChannel.open(source, StandardOpenOption.READ);
                 FileChannel output = FileChannel.open(target.path(), StandardOpenOption.WRITE)) {
                long written = 0L;
                while (written < totalBytes) {
                    long transferred = input.transferTo(written, totalBytes - written, output);
                    if (transferred <= 0L) {
                        throw new IOException("No bytes were transferred.");
                    }
                    written += transferred;
                }
            }
        }

        /// Verifies source bytes against the target.
        ///
        /// @param source source image path.
        /// @param target selected target block device.
        /// @param totalBytes source size.
        /// @param message progress message.
        /// @param reporter progress reporter.
        /// @return whether target bytes match source bytes.
        /// @throws IOException when files cannot be read.
        @Override
        public boolean verify(
                Path source,
                BlockDevice target,
                long totalBytes,
                String message,
                ProgressReporter reporter) throws IOException {
            try (FileChannel input = FileChannel.open(source, StandardOpenOption.READ);
                 FileChannel output = FileChannel.open(target.path(), StandardOpenOption.READ)) {
                ByteBuffer inputBuffer = ByteBuffer.allocate(Math.toIntExact(totalBytes));
                ByteBuffer outputBuffer = ByteBuffer.allocate(Math.toIntExact(totalBytes));
                input.read(inputBuffer);
                output.read(outputBuffer);
                inputBuffer.flip();
                outputBuffer.flip();
                return inputBuffer.equals(outputBuffer);
            }
        }
    }

    /// Image catalog service that has no images.
    @NotNullByDefault
    private static final class EmptyImageCatalogService implements ImageCatalogService {
        /// Lists no images.
        ///
        /// @return empty catalog.
        @Override
        public ImageCatalog listImages() {
            return new ImageCatalog(List.of());
        }

        /// Refuses downloads.
        ///
        /// @param image image to download.
        /// @param reporter progress reporter.
        /// @return never returns.
        /// @throws IOException always thrown.
        @Override
        public Path downloadImage(ImageEntry image, ProgressReporter reporter) throws IOException {
            throw new IOException("No images are available.");
        }
    }

    /// Refuses to flash a cached artifact while a cleanup holds its cache lock.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void refusesFlashWhileCacheIsCleaned(@TempDir Path temporaryDirectory) throws Exception {
        Path cache = temporaryDirectory.resolve("cache");
        Path image = cache.resolve("artifacts/ruyisdk/board-image/meles/1.0.0/root.raw");
        Files.createDirectories(image.getParent());
        Files.write(image, new byte[]{1});
        Path targetPath = temporaryDirectory.resolve("target.raw");
        Files.write(targetPath, new byte[8]);
        LocalFlashService service = new LocalFlashService(
                new EmptyImageCatalogService(),
                null,
                new ProcessFastbootService(),
                BlockDevicePreparer.none(),
                new AppDirectories(temporaryDirectory.resolve("config"), cache));
        Path lockPath = cache.resolve("downloads/ruyisdk/board-image/meles/1.0.0.lock");
        Files.createDirectories(lockPath.getParent());

        try (FileChannel channel = FileChannel.open(
                lockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
             @Nullable FileLock lock = channel.lock()) {
            OperationResult result = service.flash(
                    new FlashRequest(null, image, target(targetPath, 8, false, false), false),
                    NO_PROGRESS);

            assertFalse(result.success());
            assertEquals(SdkMessages.get("core.local.cacheBusy"), result.message());
        }
    }

    /// Discovers the catalog's configured cache when no directories are passed to the flash service.
    ///
    /// @param directory temporary test directory.
    /// @throws IOException when a test file or lock cannot be opened.
    @Test
    public void leasesLocalImagesFromCatalogCacheWithDefaultConstructor(@TempDir Path directory) throws IOException {
        Path cache = directory.resolve("custom-catalog-cache");
        AppDirectories directories = new AppDirectories(directory.resolve("config"), cache);
        var catalog = new RuyiImageCatalogService(directories, new RuyiRepositoryStore(directories));
        var service = new LocalFlashService(catalog);
        Path source = cache.resolve("artifacts/ruyisdk/board-image/meles/1.0.0/root.raw");
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[]{1});
        Path targetPath = Files.write(directory.resolve("target.raw"), new byte[8]);
        Path lockPath = cache.resolve("downloads/ruyisdk/board-image/meles/1.0.0.lock");

        try (@Nullable CacheLock lock = CacheLock.acquire(lockPath)) {
            assertNotNull(lock);
            OperationResult result = service.flash(
                    new FlashRequest(null, source, target(targetPath, 8, false, true), false),
                    NO_PROGRESS);

            assertFalse(result.success());
            assertEquals(SdkMessages.get("core.local.cacheBusy"), result.message());
        }
    }

    /// A declared version may have the same spelling as a materializer work directory.
    @Test
    public void flashesDeclaredArtifactWithStagingName(@TempDir Path directory) throws IOException {
        Path cache = directory.resolve("cache");
        String version = ".staging-1-123";
        Path artifact = cache.resolve("artifacts/repo/board-image/board").resolve(version).resolve("image.raw");
        Files.createDirectories(artifact.getParent());
        Files.write(artifact, new byte[]{1});
        var image = new ImageEntry("repo", "board-image", "board", version, null, "board-image/board",
                "Board", "Vendor", "board", "generic", "dd-v1", Map.of("disk", "image.raw"),
                List.of(), StrategySupport.SUPPORTED);
        var catalog = new FixedImageCatalogService(artifact) {
            @Override
            public ImageCatalog listImages() {
                return new ImageCatalog(List.of(image));
            }

            @Override
            public Path cacheDirectory() {
                return cache;
            }
        };
        var writer = new CapturingDdImageWriter(true);
        var service = new LocalFlashService(catalog, new CapturingFastbootService(), BlockDevicePreparer.none(), writer);
        Path targetPath = Files.write(directory.resolve("target.raw"), new byte[8]);
        var destination = target(targetPath, 8, false, false);
        assertTrue(service.flash(new FlashRequest(null, artifact, destination, false), NO_PROGRESS).success());
        assertTrue(service.flash(new FlashRequest(image, null, destination, false), NO_PROGRESS).success());
        Path alias = artifact.getParent().resolveSibling(".STAGING-1-123").resolve("image.raw");
        if (Files.exists(alias) && Files.isSameFile(alias, artifact)) {
            assertTrue(service.flash(new FlashRequest(null, alias, destination, false), NO_PROGRESS).success());
            assertEquals(3, writer.writeCalls.size());
        } else {
            assertEquals(2, writer.writeCalls.size());
        }
    }

    /// Rejects materializer working files before starting a flash.
    @ParameterizedTest
    @ValueSource(strings = {
            "artifacts/ruyisdk/board-image/meles/.staging-1.0.0-123/root.raw",
            "downloads/ruyisdk/board-image/meles/1.0.0/.download-partials-0/root.raw.part",
            "downloads/ruyisdk/board-image/meles/1.0.0/.import-staging-123/source",
            "imports/ruyisdk/board-image/meles/1.0.0/source"
    })
    public void rejectsStagedLocalCacheImage(String cachePath, @TempDir Path directory) throws IOException {
        Path cache = directory.resolve("cache");
        AppDirectories directories = new AppDirectories(directory.resolve("config"), cache);
        var catalog = new RuyiImageCatalogService(directories, new RuyiRepositoryStore(directories));
        var writer = new CapturingDdImageWriter(true);
        var service = new LocalFlashService(catalog, new CapturingFastbootService(), BlockDevicePreparer.none(), writer);
        Path source = cache.resolve(cachePath);
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[]{1});
        Path targetPath = Files.write(directory.resolve("target.raw"), new byte[8]);

        IOException failure = assertThrows(IOException.class, () -> service.flash(
                new FlashRequest(null, source, target(targetPath, 8, false, true), false), NO_PROGRESS));

        assertEquals(SdkMessages.get("core.flash.localImageStaging", source.toRealPath()), failure.getMessage());
        assertTrue(writer.writeCalls.isEmpty());
        assertArrayEquals(new byte[8], Files.readAllBytes(targetPath));
        if (cachePath.startsWith("artifacts/")) {
            Path alias = source.getParent().resolveSibling(".STAGING-1.0.0-123").resolve("root.raw");
            if (Files.exists(alias) && Files.isSameFile(source, alias)) {
                assertThrows(IOException.class, () -> service.flash(
                        new FlashRequest(null, alias, target(targetPath, 8, false, true), false), NO_PROGRESS));
                assertTrue(writer.writeCalls.isEmpty());
            }
        } else {
            assertFalse(Files.exists(cache.resolve("downloads/ruyisdk/board-image/meles/1.0.0.lock")));
        }
    }

    /// A same-directory alias of the download tree still protects incomplete sources.
    @Test
    public void rejectsStagedLocalCacheImageThroughTreeAlias(@TempDir Path directory) throws IOException {
        Path cache = directory.resolve("cache");
        AppDirectories directories = new AppDirectories(directory.resolve("config"), cache);
        var catalog = new RuyiImageCatalogService(directories, new RuyiRepositoryStore(directories));
        var writer = new CapturingDdImageWriter(true);
        var service = new LocalFlashService(catalog, new CapturingFastbootService(), BlockDevicePreparer.none(), writer);
        String relative = "ruyisdk/board-image/meles/1.0.0/.download-partials-0/root.raw.part";
        Path source = cache.resolve("downloads").resolve(relative);
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[]{1});
        Path alias = cache.resolve("DOWNLOADS").resolve(relative);
        assumeTrue(Files.exists(alias) && Files.isSameFile(source, alias));
        @Nullable Path rebased = ImageCacheService.resolveCacheTreeSource(cache.toRealPath(), alias);
        assertNotNull(rebased);
        assertEquals(cache.toRealPath().resolve("downloads").resolve(relative).toString(), rebased.toString());
        Path targetPath = Files.write(directory.resolve("target.raw"), new byte[8]);

        assertThrows(IOException.class, () -> service.flash(
                new FlashRequest(null, alias, target(targetPath, 8, false, true), false), NO_PROGRESS));

        assertTrue(writer.writeCalls.isEmpty());
        assertArrayEquals(new byte[8], Files.readAllBytes(targetPath));
    }

    /// Holds the possible owners of a legacy materializer path before preparing the target.
    @Test
    public void protectsLegacyStagedLocalCacheImage(@TempDir Path directory) throws IOException {
        Path cache = directory.resolve("cache");
        AppDirectories directories = new AppDirectories(directory.resolve("config"), cache);
        var catalog = new RuyiImageCatalogService(directories, new RuyiRepositoryStore(directories));
        var service = new LocalFlashService(catalog);
        Path source = cache.resolve("artifacts/ruyisdk/board-image/meles/1.0.0.tmp-123/root.raw");
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[]{1});
        Path targetPath = Files.write(directory.resolve("target.raw"), new byte[8]);
        Path downloadPackage = cache.resolve("downloads/ruyisdk/board-image/meles");

        for (String version : List.of("1.0.0", "1.0.0.tmp-123")) {
            try (@Nullable CacheLock lock = CacheLock.acquire(downloadPackage.resolve(version + ".lock"))) {
                assertNotNull(lock);
                OperationResult result = service.flash(
                        new FlashRequest(null, source, target(targetPath, 8, false, true), false), NO_PROGRESS);

                assertFalse(result.success());
                assertEquals(SdkMessages.get("core.local.cacheBusy"), result.message());
                assertArrayEquals(new byte[8], Files.readAllBytes(targetPath));
            }
        }
    }

    /// Keeps using the selected file when a cache alias is removed during device preparation.
    ///
    /// @param directory temporary test directory.
    /// @throws IOException when a test file cannot be opened.
    @Test
    public void flashesResolvedLocalSourceWhenCacheAliasDisappears(@TempDir Path directory) throws IOException {
        Path cache = directory.resolve("cache");
        AppDirectories directories = new AppDirectories(directory.resolve("config"), cache);
        var catalog = new RuyiImageCatalogService(directories, new RuyiRepositoryStore(directories));
        Path source = Files.write(directory.resolve("external.raw"), new byte[]{1});
        Path alias = cache.resolve("artifacts/ruyisdk/board-image/meles/1.0.0/root.raw");
        Files.createDirectories(alias.getParent());
        try {
            Files.createSymbolicLink(alias, source);
        } catch (IOException | SecurityException | UnsupportedOperationException exception) {
            assumeTrue(false, "Symbolic links are not available: " + exception);
        }
        Path targetPath = Files.write(directory.resolve("target.raw"), new byte[8]);
        var writer = new CapturingDdImageWriter(true);
        var preparer = new BlockDevicePreparer() {
            /// Requests preparation so the alias can be removed between source validation and writing.
            @Override
            public boolean shouldPrepare(BlockDevice target) {
                return true;
            }

            /// Removes the original cache entry while leaving the selected external image intact.
            @Override
            public BlockDevice prepare(BlockDevice target, ProgressReporter reporter) throws IOException {
                Files.delete(alias);
                return target;
            }
        };
        var service = new LocalFlashService(catalog, new CapturingFastbootService(), preparer, writer);

        OperationResult result = service.flash(
                new FlashRequest(null, alias, target(targetPath, 8, false, false), true),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(source.toRealPath(), writer.writeSource);
        assertEquals(source.toRealPath(), writer.verifySource);
    }

    /// Stops before writing a device when the cache root changes in a flash progress callback.
    @Test
    public void abortsFlashIfCacheRootIsReplaced(@TempDir Path directory) throws IOException {
        assumeTrue(!System.getProperty("os.name", "").startsWith("Windows"));
        Path cache = directory.resolve("cache");
        Path source = cache.resolve("artifacts/ruyisdk/board-image/meles/1/image.raw");
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[]{1, 2, 3});
        var catalog = new FixedImageCatalogService(source) {
            /// Supplies the root used to acquire the flash source lock.
            @Override
            public Path cacheDirectory() {
                return cache;
            }
        };
        var writer = new CapturingDdImageWriter(true);
        var service = new LocalFlashService(catalog, null, new ProcessFastbootService(), BlockDevicePreparer.none(), writer);
        Path target = Files.write(directory.resolve("target.raw"), new byte[8]);
        var image = imageEntry("dd-v1", Map.of("disk", "image.raw"));

        assertThrows(IOException.class, () -> service.flash(
                new FlashRequest(image, null, target(target, 8, false, false), false), event -> {
                    if ("flash".equals(event.stage())) {
                        try {
                            Files.move(cache, directory.resolve("previous"));
                            Files.createDirectories(source.getParent());
                            Files.write(source, new byte[]{9, 8, 7});
                        } catch (IOException failure) {
                            throw new java.io.UncheckedIOException(failure);
                        }
                    }
                }));
        assertTrue(writer.writeCalls.isEmpty());
    }

    /// A delegated download using the default callback stays leased through the device write.
    @Test
    public void protectsDefaultCatalogFlash(@TempDir Path directory) throws IOException {
        Path cache = directory.resolve("cache");
        Path source = cache.resolve("artifacts/ruyisdk/board-image/meles/1/image.raw");
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[]{1, 2, 3});
        var catalog = new FixedImageCatalogService(source) {
            @Override
            public Path cacheDirectory() {
                return cache;
            }
        };
        var cleanup = new ImageCacheService(new AppDirectories(directory.resolve("config"), cache));
        var writer = new CapturingDdImageWriter(true);
        var service = new LocalFlashService(catalog, null, new ProcessFastbootService(), BlockDevicePreparer.none(), writer);
        Path target = Files.write(directory.resolve("target.raw"), new byte[8]);
        var image = imageEntry("dd-v1", Map.of("disk", "image.raw"));
        var attempts = new AtomicInteger();
        var result = service.flash(new FlashRequest(image, null, target(target, 8, false, false), false), event -> {
            if ("flash".equals(event.stage())) {
                assertEquals(1, cleanup.cleanAll().skipped().size());
                assertTrue(Files.exists(source));
                attempts.incrementAndGet();
            }
        });
        assertTrue(result.success(), result.message());
        assertTrue(attempts.get() > 0);
        assertEquals(1, writer.writeCalls.size());
        var alternate = new AppDirectories(directory.resolve("config"), directory.resolve("app-cache"));
        var configured = new LocalFlashService(catalog, null, new CapturingFastbootService(), BlockDevicePreparer.none(), alternate);
        Path lockPath = cache.resolve("downloads/ruyisdk/board-image/meles/1.lock");
        try (var lock = CacheLock.acquireVersion(cache, lockPath)) {
            assertNotNull(lock);
            var busy = configured.flash(new FlashRequest(image, null, target(target, 8, false, false), false), NO_PROGRESS);
            assertFalse(busy.success());
            assertEquals(SdkMessages.get("core.local.cacheBusy"), busy.message());
        }
        assertEquals(1, cleanup.cleanAll().removedFiles());
    }

    /// Uses the catalog's image access callback for a dd flash without an advertised lease.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void leasesCacheVersionForDdFlash(@TempDir Path temporaryDirectory) throws Exception {
        Path artifact = temporaryDirectory.resolve("artifact").resolve("image.raw");
        Files.createDirectories(artifact.getParent());
        Files.write(artifact, new byte[]{1, 2, 3});
        Path targetPath = temporaryDirectory.resolve("target.raw");
        Files.write(targetPath, new byte[8]);
        RecordingCatalogService catalog = new RecordingCatalogService(artifact);
        ImageEntry image = imageEntry("dd-v1", Map.of("disk", "image.raw"));

        OperationResult result = new LocalFlashService(
                catalog,
                null,
                new ProcessFastbootService(),
                BlockDevicePreparer.none(),
                new CapturingDdImageWriter(true)).flash(
                new FlashRequest(image, null, target(targetPath, 8, false, false), false),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(1, catalog.leased.get());
    }

    /// Uses the catalog's image access callback for a fastboot flash without an advertised lease.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void leasesCacheVersionForFastbootFlash(@TempDir Path temporaryDirectory) throws Exception {
        Path artifactDirectory = temporaryDirectory.resolve("artifact");
        Files.createDirectories(artifactDirectory);
        Files.write(artifactDirectory.resolve("boot.ext4"), new byte[]{1, 2, 3});
        RecordingCatalogService catalog = new RecordingCatalogService(artifactDirectory);
        ImageEntry image = imageEntry("fastboot-v1", Map.of("boot", "boot.ext4"));
        FastbootDevice device = new FastbootDevice("test-fastboot", "test-fastboot", "fastboot");

        OperationResult result = new LocalFlashService(catalog, new CapturingFastbootService()).flash(
                new FlashRequest(image, null, FlashTarget.fastbootDevice(device), false),
                NO_PROGRESS);

        assertTrue(result.success(), result.message());
        assertEquals(1, catalog.leased.get());
    }

    /// Catalog service that records image access without advertising a cache lease.
    @NotNullByDefault
    private static final class RecordingCatalogService implements ImageCatalogService {
        /// Materialized image path.
        private final Path path;

        /// Number of image access callbacks.
        private final AtomicInteger leased = new AtomicInteger();

        /// Creates the recording catalog.
        ///
        /// @param path materialized image path.
        private RecordingCatalogService(Path path) {
            this.path = path;
        }

        /// Lists no images.
        ///
        /// @return empty catalog.
        @Override
        public ImageCatalog listImages() {
            return new ImageCatalog(List.of());
        }

        /// Returns the fixed image path.
        ///
        /// @param image image to download.
        /// @param reporter progress reporter.
        /// @return fixed image path.
        @Override
        public Path downloadImage(ImageEntry image, ProgressReporter reporter) {
            return path;
        }

        /// Records an image access and runs the action.
        ///
        /// @param image image to download.
        /// @param reporter progress reporter.
        /// @param action action receiving the materialized path.
        /// @param <T> action result type.
        /// @return action result.
        /// @throws IOException when the action fails.
        @Override
        public <T> T withDownloadedImage(
                ImageEntry image,
                ProgressReporter reporter,
                ImageAccess<T> action) throws IOException {
            leased.incrementAndGet();
            return action.run(path);
        }
    }

    /// Locks local images that live inside the download tree.
    ///
    /// @param temporaryDirectory temporary test directory.
    /// @throws Exception when fixture files cannot be written.
    @Test
    public void locksLocalImagesInsideDownloadTree(@TempDir Path temporaryDirectory) throws Exception {
        Path cache = temporaryDirectory.resolve("cache");
        Path image = cache.resolve("downloads/ruyisdk/board-image/meles/1.0.0/image.raw");
        Files.createDirectories(image.getParent());
        Files.write(image, new byte[]{1});
        Path targetPath = temporaryDirectory.resolve("target.raw");
        Files.write(targetPath, new byte[8]);
        LocalFlashService service = new LocalFlashService(
                new EmptyImageCatalogService(),
                null,
                new ProcessFastbootService(),
                BlockDevicePreparer.none(),
                new AppDirectories(temporaryDirectory.resolve("config"), cache));
        Path lockPath = cache.resolve("downloads/ruyisdk/board-image/meles/1.0.0.lock");

        try (@Nullable CacheLock lock = CacheLock.acquire(lockPath)) {
            assertNotNull(lock);
            OperationResult result = service.flash(
                    new FlashRequest(null, image, target(targetPath, 8, false, false), false),
                    NO_PROGRESS);

            assertFalse(result.success());
            assertEquals(SdkMessages.get("core.local.cacheBusy"), result.message());
            assertTrue(Files.exists(image));
        }
    }

    /// Image catalog service returning a fixed materialized path.
    @NotNullByDefault
    private static class FixedImageCatalogService implements ImageCatalogService {
        /// Materialized image path.
        private final Path path;

        /// Creates the fixed image service.
        ///
        /// @param path materialized image path.
        private FixedImageCatalogService(Path path) {
            this.path = path;
        }

        /// Lists no images.
        ///
        /// @return empty catalog.
        @Override
        public ImageCatalog listImages() {
            return new ImageCatalog(List.of());
        }

        /// Returns the fixed image path.
        ///
        /// @param image image to download.
        /// @param reporter progress reporter.
        /// @return fixed image path.
        @Override
        public Path downloadImage(ImageEntry image, ProgressReporter reporter) {
            return path;
        }
    }
}
