// Copyright (c) 2026 Glavo
// SPDX-License-Identifier: MPL-2.0

package org.glavo.ruyi.imager.core.image;

import org.glavo.ruyi.imager.core.AppDirectories;
import org.glavo.ruyi.imager.core.ProgressEvent;
import org.glavo.ruyi.imager.core.ProgressReporter;
import org.glavo.ruyi.imager.core.ProvisionStrategies;
import org.glavo.ruyi.imager.core.repo.RuyiRepositoryEntry;
import org.glavo.ruyi.imager.core.repo.RuyiRepositoryMetadata;
import org.glavo.ruyi.imager.core.repo.RuyiRepositoryStore;
import org.glavo.ruyi.imager.core.SdkMessages;
import org.glavo.ruyi.imager.core.StrategySupport;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.tomlj.Toml;
import org.tomlj.TomlArray;
import org.tomlj.TomlParseError;
import org.tomlj.TomlParseOptions;
import org.tomlj.TomlParseResult;
import org.tomlj.TomlTable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Ruyi-backed image catalog service.
@NotNullByDefault
public final class RuyiImageCatalogService implements ImageCatalogService {
    /// Prefix of local import staging directories inside a download version.
    static final String IMPORT_STAGING_DIRECTORY_PREFIX = ".import-staging-";

    /// Logger for image catalog operations.
    private static final Logger LOGGER = LoggerFactory.getLogger(RuyiImageCatalogService.class);

    /// Known Ruyi device vendor id to display-name mapping.
    private static final @Unmodifiable Map<String, String> DEVICE_MANUFACTURERS = Map.ofEntries(
            Map.entry("awol", "Allwinner"),
            Map.entry("canaan", "Canaan"),
            Map.entry("milkv", "Milk-V"),
            Map.entry("pine64", "Pine64"),
            Map.entry("sifive", "SiFive"),
            Map.entry("sipeed", "Sipeed"),
            Map.entry("spacemit", "SpacemiT"),
            Map.entry("starfive", "StarFive"),
            Map.entry("wch", "WinChipHead"));

    /// Application directories used to find metadata and downloads.
    private final AppDirectories directories;

    /// Repository store used to locate Ruyi metadata.
    private final RuyiRepositoryStore repositoryStore;

    /// Downloader used for Ruyi distfiles.
    private final RuyiDistfileDownloader downloader;

    /// Materializer used to prepare flashable artifacts.
    private final RuyiImageMaterializer materializer;

    /// Cached catalog snapshot read from repository metadata.
    private @Nullable ImageCatalog cachedCatalog;

    /// Cached catalog containing every repository declaration, or null when not loaded.
    private @Nullable ImageCatalog declaredCatalog;

    /// Creates the catalog service.
    ///
    /// @param directories application directories.
    /// @param repositoryStore repository store.
    public RuyiImageCatalogService(AppDirectories directories, RuyiRepositoryStore repositoryStore) {
        this(directories, repositoryStore, new RuyiDistfileDownloader());
    }

    /// Creates the catalog service.
    ///
    /// @param directories application directories.
    /// @param repositoryStore repository store.
    /// @param downloader distfile downloader.
    public RuyiImageCatalogService(
            AppDirectories directories,
            RuyiRepositoryStore repositoryStore,
            RuyiDistfileDownloader downloader) {
        this(directories, repositoryStore, downloader, new RuyiImageMaterializer());
    }

    /// Creates the catalog service.
    ///
    /// @param directories application directories.
    /// @param repositoryStore repository store.
    /// @param downloader distfile downloader.
    /// @param materializer image materializer.
    public RuyiImageCatalogService(
            AppDirectories directories,
            RuyiRepositoryStore repositoryStore,
            RuyiDistfileDownloader downloader,
            RuyiImageMaterializer materializer) {
        this.directories = directories;
        this.repositoryStore = repositoryStore;
        this.downloader = downloader;
        this.materializer = materializer;
    }

    /// Lists images from the local metadata cache.
    ///
    /// @return currently known image catalog.
    /// @throws IOException when local metadata cannot be read.
    @Override
    public synchronized ImageCatalog listImages() throws IOException {
        ImageCatalog catalog = cachedCatalog;
        if (catalog != null) {
            int imageCount = catalog.images().size();
            LOGGER.atDebug().log(() -> "Using cached image catalog. images=" + imageCount);
            return catalog;
        }

        catalog = loadImages(true);
        cachedCatalog = catalog;
        return catalog;
    }

    /// Lists every declared image from each repository without cross-repository de-duplication.
    ///
    /// @return every declared image.
    /// @throws IOException when local metadata cannot be read.
    @Override
    public synchronized @Unmodifiable List<ImageEntry> declaredImages() throws IOException {
        @Nullable ImageCatalog catalog = declaredCatalog;
        if (catalog == null) {
            catalog = loadImages(false);
            declaredCatalog = catalog;
        }
        return catalog.images();
    }

    /// Reads current declarations from the owning repository without invalidating other cached images.
    @Override
    public @Unmodifiable List<ImageEntry> freshPackageDeclarations(String repoId, String category, String name)
            throws IOException {
        Path cache = directories.cacheDirectory();
        if (!ImageCacheService.isSafeComponent(cache, repoId) || !ImageCacheService.isSafeComponent(cache, category)
                || !ImageCacheService.isSafeComponent(cache, name)) {
            return List.of();
        }
        Path requestedRepo = cache.getFileSystem().getPath(repoId);
        Path requestedCategory = requestedRepo.resolve(category);
        Path requestedPackage = requestedCategory.resolve(name);
        ArrayList<ImageEntry> result = new ArrayList<>();
        for (RuyiRepositoryEntry entry : repositoryStore.readActiveEntries()) {
            Path repo = cache.getFileSystem().getPath(entry.id());
            if (!matchesCachePath(requestedRepo, repo) || !directoryExists(repositoryStore.resolveRoot(entry))) {
                continue;
            }
            RuyiRepositoryMetadata metadata = repositoryStore.readMetadata(entry);
            @Nullable Path packages = resolvePackageRoot(metadata.root());
            if (packages == null) {
                continue;
            }
            Path combos = repo.resolve("image-combo");
            if (matchesCachePath(requestedCategory, combos)) {
                DirectoryStream.Filter<Path> selected = path -> matchesCachePath(requestedPackage, combos.resolve(comboName(path)));
                for (ImageEntry image : readRepositoryImages(metadata, selected)) {
                    if ("image-combo".equals(image.category()) && matchesCachePath(requestedPackage, combos.resolve(image.name()))) {
                        result.add(image);
                    }
                }
                continue;
            }
            try (var categories = Files.newDirectoryStream(packages)) {
                for (Path categoryPath : categories) {
                    Path actualCategory = repo.resolve(categoryPath.getFileName().toString());
                    if (!matchesCachePath(requestedCategory, actualCategory) || !directoryExists(categoryPath)) {
                        continue;
                    }
                    try (var matches = Files.newDirectoryStream(categoryPath)) {
                        for (Path match : matches) {
                            if (matchesCachePath(requestedPackage, actualCategory.resolve(match.getFileName().toString())) && directoryExists(match)) {
                                readPackage(metadata, categoryPath.getFileName().toString(), match, readDeviceIds(metadata.root()),
                                        readRepoMessages(metadata.root().resolve("messages.toml")), result);
                            }
                        }
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    /// Resolves metadata spelling against the physical package directories in the cache.
    private boolean matchesCachePath(Path requested, Path candidate) throws IOException {
        if (requested.toString().equals(candidate.toString())) {
            return true;
        }
        if (!ImageCacheService.aliasKey(requested.toString()).equals(ImageCacheService.aliasKey(candidate.toString()))) {
            return false;
        }
        for (String tree : List.of("downloads", "artifacts", "imports")) {
            Path root = directories.cacheDirectory().resolve(tree);
            if (ImageCacheService.isSamePhysicalDirectory(root.resolve(requested), root.resolve(candidate))) {
                return true;
            }
        }
        return false;
    }

    /// Only a missing path or a non-directory can be treated as an absent metadata directory.
    private static boolean directoryExists(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class).isDirectory();
        } catch (NoSuchFileException _) {
            return false;
        }
    }

    /// Invalidates the in-memory image catalog cache.
    @Override
    public synchronized void invalidateCache() {
        cachedCatalog = null;
        declaredCatalog = null;
        LOGGER.info("Image catalog cache invalidated.");
    }

    /// Loads images from repository metadata.
    ///
    /// @param deduplicate whether images declared by several repositories collapse to one entry.
    /// @return loaded image catalog.
    /// @throws IOException when local metadata cannot be read.
    private ImageCatalog loadImages(boolean deduplicate) throws IOException {
        LOGGER.info("Listing image catalog.");
        ArrayList<ImageEntry> images = new ArrayList<>();
        HashSet<List<String>> seenPackages = new HashSet<>();

        for (RuyiRepositoryEntry entry : repositoryStore.readActiveEntries()) {
            Path root = repositoryStore.resolveRoot(entry);
            if (!directoryExists(root)) {
                LOGGER.atInfo().log(() -> "Skipping repository without local root. id=" + entry.id() + ", root=" + root);
                continue;
            }

            RuyiRepositoryMetadata metadata = repositoryStore.readMetadata(entry);
            int beforeCount = images.size();
            for (ImageEntry image : readRepositoryImages(metadata, null)) {
                if (!deduplicate || seenPackages.add(List.of(image.category(), image.name(), image.version()))) {
                    images.add(image);
                }
            }
            int addedCount = images.size() - beforeCount;
            LOGGER.atInfo().log(() -> "Repository images loaded. repo=" + entry.id() + ", added=" + addedCount);
        }

        images.sort(Comparator.comparing(ImageEntry::displayName).thenComparing(ImageEntry::atom));
        LOGGER.atInfo().log(() -> "Image catalog listed. images=" + images.size());
        return new ImageCatalog(images);
    }

    /// Downloads a selected image.
    ///
    /// @param image image to download.
    /// @param reporter progress reporter.
    /// @return local image path.
    /// @throws IOException when the download directory cannot be prepared.
    @Override
    public Path downloadImage(ImageEntry image, ProgressReporter reporter) throws IOException {
        return withDownloadedImage(image, reporter, result -> result);
    }

    /// Reports support for holding a version lock across download and the caller's action.
    ///
    /// @return true because this catalog can keep a cache lease for the entire action.
    @Override
    public boolean supportsCacheLease() {
        return true;
    }

    /// Returns the cache root that uses the standard per-version lock layout.
    ///
    /// @return application cache root.
    @Override
    public Path cacheDirectory() {
        return directories.cacheDirectory();
    }

    /// Holds the version lock from the start of the download until the action returns.
    ///
    /// @param image image metadata.
    /// @param reporter progress reporter.
    /// @param action action to perform with the materialized image.
    /// @param <T> action result type.
    /// @return action result.
    /// @throws IOException when the lock, download, materialization, or action fails.
    @Override
    public <T> T withDownloadedImage(
            ImageEntry image,
            ProgressReporter reporter,
            ImageAccess<T> action) throws IOException {
        CacheRootIdentity root = new CacheRootIdentity(physicalCacheRoot());
        Path directory = downloadDirectory(root.path(), image);
        try (var leases = CacheInputLeases.acquire(root, versionLock(directory), cacheInputs(directory, image, List.of()))) {
            Path artifact = downloadAndMaterialize(image, leases, reporter);
            root.verify();
            T result = action.run(artifact);
            root.verify();
            return result;
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    /// Lists manual inputs followed by existing archives that the downloader may reuse.
    private static List<Path> cacheInputs(Path directory, ImageEntry image, List<Path> manualInputs) {
        ArrayList<Path> inputs = new ArrayList<>(manualInputs);
        for (RuyiDistfile file : image.distfiles()) {
            Path archive = directory.resolve(file.name());
            if (Files.isRegularFile(archive)) {
                inputs.add(archive);
            }
        }
        return inputs;
    }

    /// Returns the compatibility lock used by one download version.
    private static Path versionLock(Path directory) {
        return directory.resolveSibling(directory.getFileName() + ".lock");
    }

    /// Prepares and checks the version directory under the captured cache root.
    private static void prepareDownloadDirectory(CacheRootIdentity root, Path directory) throws IOException {
        try (var bound = CacheTreeRemoval.bindDownloadVersion(root.path(), root.path().relativize(directory), root.identity())) {
            bound.verifyIdentity();
        }
    }

    /// Imports files under the same cross-process lock used by download and materialization.
    @Override
    public @Unmodifiable List<RuyiDistfile> prepareLocalImage(
            ImageEntry image, List<Path> sources, boolean allowDownload, ProgressReporter reporter) throws IOException {
        for (ImageComponent component : image.components()) {
            if (!ProvisionStrategies.canCombine(image.strategy(), component.strategy())) {
                throw new IOException(SdkMessages.get("core.flash.unsupportedStrategy", component.strategy()));
            }
            if (ProvisionStrategies.isFastboot(component.strategy())) {
                @Nullable String error = ProvisionStrategies.fastbootPartitionError(component.strategy(), component.partitionMap().keySet());
                if (error != null) {
                    throw new IOException(error);
                }
            }
        }
        CacheRootIdentity rootIdentity = new CacheRootIdentity(physicalCacheRoot());
        Path root = rootIdentity.path();
        Path directory = downloadDirectory(root, image);
        try (var leases = CacheInputLeases.acquire(rootIdentity, versionLock(directory), cacheInputs(directory, image, sources))) {
            prepareDownloadDirectory(rootIdentity, directory);
            Set<RuyiDistfile> imported = new HashSet<>();
            for (Path source : leases.inputs().subList(0, sources.size())) {
                rootIdentity.verify();
                imported.addAll(importLocalFile(image, source, rootIdentity, directory, reporter));
            }
            List<RuyiDistfile> missing = new ArrayList<>();
            List<Path> verifiedFiles = new ArrayList<>();
            for (RuyiDistfile file : image.distfiles()) {
                DistfileIntegrity.checkInterrupted();
                rootIdentity.verify();
                Path cached = directory.resolve(file.name());
                Path verified = Files.isRegularFile(cached) ? leases.verifiedInput(cached) : cached;
                if (imported.contains(file)
                        || (DistfileIntegrity.hasSupportedChecksum(file) && DistfileIntegrity.verify(verified, file))) {
                    verifiedFiles.add(verified);
                } else if (allowDownload) {
                    if (!DistfileIntegrity.hasSupportedChecksum(file)) {
                        throw new IOException(SdkMessages.get("core.download.noSupportedChecksum", file.name()));
                    }
                    verifiedFiles.add(downloadVerifiedDistfile(file, directory, image.distfiles(), leases, reporter));
                } else {
                    if (file.fetchRestricted()) {
                        RuyiDistfileDownloader.relocateStaging(directory, file, image.distfiles());
                    }
                    missing.add(file);
                }
            }
            if (!missing.isEmpty()) {
                return List.copyOf(missing);
            }
            Path prepared = materialize(image, rootIdentity, verifiedFiles, reporter);
            for (String relative : image.partitionMap().values()) {
                Path partition = Files.isDirectory(prepared) ? prepared.resolve(relative) : prepared;
                if (Files.size(partition) == 0) {
                    throw new IOException(SdkMessages.get("core.flash.emptyImage", partition));
                }
            }
            DistfileIntegrity.checkInterrupted();
            rootIdentity.verify();
            return List.of();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    /// Copies into isolated staging before identifying and publishing matching cache entries.
    ///
    /// The caller holds the version lock through archive verification and publication.
    private @Unmodifiable List<RuyiDistfile> importLocalFile(
            ImageEntry image, Path source, CacheRootIdentity rootIdentity, Path directory, ProgressReporter reporter)
            throws IOException {
        rootIdentity.verify();
        long size = Files.size(source);
        if (size == 0 || image.distfiles().stream().noneMatch(file ->
                DistfileIntegrity.hasSupportedChecksum(file)
                        && (file.sizeBytes() == null || file.sizeBytes() == size))) {
            throw new IOException(SdkMessages.get("core.local.noMatch", source));
        }
        // Stage under the version so publication cannot turn into a cross-filesystem copy.
        Path stagingDirectory = Files.createTempDirectory(directory, IMPORT_STAGING_DIRECTORY_PREFIX);
        Path staging = stagingDirectory.resolve("source");
        Path publication = stagingDirectory.resolve("publication");
        try (Cleanup _ = () -> deleteImportWork(rootIdentity, stagingDirectory);
             Cleanup _ = () -> deleteImportWork(rootIdentity, staging)) {
            DistfileIntegrity.Fingerprint fingerprint;
            try (var output = openPrivateImportFile(staging)) {
                fingerprint = DistfileIntegrity.read(source, output, reporter, image.distfiles());
            }
            @Unmodifiable List<RuyiDistfile> matches = image.distfiles().stream()
                    .filter(DistfileIntegrity::hasSupportedChecksum)
                    .filter(file -> fingerprint.size() > 0 && DistfileIntegrity.matches(fingerprint, file)).toList();
            if (matches.isEmpty()) {
                throw new IOException(SdkMessages.get("core.local.noMatch", source));
            }
            for (int i = 0; i < matches.size(); i++) {
                rootIdentity.verify();
                RuyiDistfile file = matches.get(i);
                DistfileIntegrity.checkInterrupted();
                Path target = directory.resolve(file.name());
                RuyiDistfileDownloader.relocateStaging(directory, file, image.distfiles());
                if (hasVerifiedImport(target, file)) {
                    continue;
                }
                if (i == matches.size() - 1) {
                    publishLocalImport(staging, target, file);
                    continue;
                }
                try (Cleanup _ = () -> deleteImportWork(rootIdentity, publication)) {
                    try (var output = openPrivateImportFile(publication)) {
                        var copied = DistfileIntegrity.read(staging, output, reporter, List.of(file));
                        if (!DistfileIntegrity.matches(copied, file)) {
                            throw new IOException(SdkMessages.get("core.local.changed", source));
                        }
                    }
                    DistfileIntegrity.checkInterrupted();
                    rootIdentity.verify();
                    publishLocalImport(publication, target, file);
                }
            }
            return matches;
        }
    }

    /// Removes staged import work only while the original root is still named.
    private static void deleteImportWork(CacheRootIdentity root, Path path) throws IOException {
        root.verify();
        Files.deleteIfExists(path);
    }

    /// Creates a staged import file with owner-only permissions where POSIX permissions are supported.
    private static OutputStream openPrivateImportFile(Path path) throws IOException {
        if (Files.getFileStore(path.getParent()).supportsFileAttributeView(PosixFileAttributeView.class)) {
            var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            return Channels.newOutputStream(FileChannel.open(path,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), permissions));
        }
        return Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    /// Cleans up a staging entry while preserving the primary operation's exception.
    @NotNullByDefault
    @FunctionalInterface
    private interface Cleanup extends AutoCloseable {
        @Override
        void close() throws IOException;
    }

    /// Checks an existing destination without overwriting conflicting content.
    ///
    /// @param target destination archive.
    /// @param file expected archive declaration.
    /// @return whether a matching file is already cached.
    /// @throws IOException when the destination exists with conflicting content.
    private static boolean hasVerifiedImport(Path target, RuyiDistfile file) throws IOException {
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!DistfileIntegrity.verify(target, file)) {
            throw new IOException(SdkMessages.get("core.local.cacheConflict", target));
        }
        return true;
    }

    /// Publishes a verified archive without replacing an existing destination.
    ///
    /// A hard link exposes the complete file in one operation. When the storage cannot create hard
    /// links (for example exFAT on Linux), a same-volume move without replacement publishes the
    /// staged archive instead, so local imports remain available without copying the data and
    /// without overwriting an existing destination.
    ///
    /// @param staged verified archive on the destination filesystem.
    /// @param target final archive path.
    /// @param file expected archive declaration.
    /// @throws IOException when publication is unsupported or a conflicting archive already exists.
    static void publishLocalImport(Path staged, Path target, RuyiDistfile file) throws IOException {
        try {
            Files.createLink(target, staged);
        } catch (FileAlreadyExistsException occupied) {
            if (!hasVerifiedImport(target, file)) {
                throw occupied;
            }
        } catch (IOException | UnsupportedOperationException linkFailure) {
            // Some file systems do not support hard links.
            // The fallback must publish without replacing a concurrently created archive.
            if (!publishWithoutReplacing(staged, target, file, linkFailure)) {
                throw new IOException("Cannot publish local archive without replacing an existing file: " + target,
                        linkFailure);
            }
        }
    }

    /// Publishes a staged archive without replacing an existing file.
    ///
    /// @param staged verified archive on the destination filesystem.
    /// @param target final archive path.
    /// @param file expected archive declaration.
    /// @param failure original hard-link failure to report when the move is unsupported.
    /// @return whether an archive is available at the destination.
    /// @throws IOException when the archive cannot be moved or the destination holds other content.
    static boolean publishWithoutReplacing(Path staged, Path target, RuyiDistfile file, Throwable failure)
            throws IOException {
        @Nullable Path parent = target.getParent();
        if (parent == null
                || staged.getFileSystem() != FileSystems.getDefault()
                || target.getFileSystem() != FileSystems.getDefault()) {
            return false;
        }
        try {
            if (!Files.getFileStore(staged).equals(Files.getFileStore(parent))) {
                return false;
            }
        } catch (IOException storeFailure) {
            storeFailure.addSuppressed(failure);
            throw storeFailure;
        }
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            return hasVerifiedImport(target, file);
        }
        try {
            CacheTreeRemoval.moveWithoutReplacing(staged, target);
        } catch (FileAlreadyExistsException occupied) {
            if (!hasVerifiedImport(target, file)) {
                throw occupied;
            }
        } catch (IOException moveFailure) {
            moveFailure.addSuppressed(failure);
            throw moveFailure;
        }
        return true;
    }

    /// Downloads and materializes an image while the caller holds its cache lock.
    private Path downloadAndMaterialize(ImageEntry image, CacheInputLeases leases, ProgressReporter reporter)
            throws IOException {
        CacheRootIdentity rootIdentity = leases.root();
        Path root = rootIdentity.path();
        if (image.distfiles().isEmpty()) {
            LOGGER.atWarn().log(() -> "Image has no distfiles. atom=" + image.atom());
            throw new IOException(SdkMessages.get("core.download.imageNoDistfiles", image.atom()));
        }

        Path downloadDirectory = downloadDirectory(root, image);
        prepareDownloadDirectory(rootIdentity, downloadDirectory);
        LOGGER.atInfo().log(() -> "Downloading image. atom="
                + image.atom()
                + ", distfiles="
                + image.distfiles().size()
                + ", downloadDirectory="
                + downloadDirectory);

        ArrayList<Path> downloadedDistfiles = new ArrayList<>();
        long declaredBytes = ImageProgressAggregator.declaredBytes(image);
        long completedBytes = 0L;
        int itemCount = image.distfiles().size();
        int itemIndex = 0;
        for (RuyiDistfile distfile : image.distfiles()) {
            itemIndex++;
            downloadedDistfiles.add(downloadVerifiedDistfile(distfile, downloadDirectory, image.distfiles(), leases,
                    ImageProgressAggregator.wrap(reporter, completedBytes, declaredBytes, itemIndex, itemCount)));
            @Nullable Long sizeBytes = distfile.sizeBytes();
            if (sizeBytes != null && sizeBytes > 0L) {
                completedBytes += sizeBytes;
            }
        }
        return materialize(image, rootIdentity, downloadedDistfiles, reporter);
    }

    /// Resolves the verified archive while preserving the original cached input across progress callbacks.
    private Path downloadVerifiedDistfile(RuyiDistfile file, Path directory, List<RuyiDistfile> archives,
            CacheInputLeases leases, ProgressReporter reporter) throws IOException {
        leases.root().verify();
        Path archive = directory.resolve(file.name());
        @Nullable Path original = Files.isRegularFile(archive) ? leases.verifiedInput(archive) : null;
        Path downloaded = downloader.downloadManaged(file, directory, leases.root(), archives, reporter);
        Path verified = leases.verifiedInput(downloaded);
        boolean changed = original == null || !original.toString().equals(verified.toString());
        if (changed && (Files.isSymbolicLink(downloaded)
                || (original != null && !DistfileIntegrity.verify(verified, file)))) {
            throw new IOException("Cache input identity changed: " + downloaded);
        }
        return verified;
    }

    /// Prepares verified distfiles in declaration order while the image cache is locked.
    private Path materialize(
            ImageEntry image, CacheRootIdentity root, List<Path> downloadedDistfiles, ProgressReporter reporter)
            throws IOException {
        Path artifactDirectory = root.path()
                .resolve("artifacts")
                .resolve(image.repoId())
                .resolve(image.category())
                .resolve(image.name())
                .resolve(image.version());
        Path result = materializer.materializeLocked(image, List.copyOf(downloadedDistfiles), artifactDirectory, root, reporter);
        reporter.report(ProgressEvent.indeterminate("download", SdkMessages.get("core.download.imageComplete", image.atom())));
        LOGGER.atInfo().log(() -> "Image download completed. atom=" + image.atom() + ", artifact=" + result);
        return result;
    }

    /// Returns a lightweight cache status for one image.
    ///
    /// @param image image to inspect.
    /// @return image cache status.
    /// @throws IOException when the cache cannot be inspected.
    @Override
    public ImageCacheStatus cacheStatus(ImageEntry image) throws IOException {
        List<RuyiDistfile> distfiles = image.distfiles();
        if (distfiles.isEmpty()) {
            LOGGER.atDebug().log(() -> "Cache status unknown for image without distfiles. atom=" + image.atom());
            return ImageCacheStatus.unknown(0);
        }

        Path downloadDirectory = downloadDirectory(image);
        int cachedDistfiles = 0;
        long cachedBytes = 0L;
        long expectedBytes = 0L;
        boolean totalBytesKnown = true;
        boolean partialCachePresent = false;
        boolean manualDownloadRequired = false;

        for (RuyiDistfile distfile : distfiles) {
            @Nullable Long distfileSize = distfile.sizeBytes();
            if (distfileSize == null) {
                totalBytesKnown = false;
            } else {
                expectedBytes += distfileSize;
            }

            Path target = downloadDirectory.resolve(distfile.name());
            boolean cached = false;
            if (Files.isRegularFile(target)) {
                long size = Files.size(target);
                if (distfileSize == null || size == distfileSize) {
                    cached = true;
                    cachedDistfiles++;
                    cachedBytes += size;
                }
            }

            if (!cached) {
                if (distfile.fetchRestricted()) {
                    manualDownloadRequired = true;
                }

                @Nullable Path partial = RuyiDistfileDownloader.partialPath(distfile, downloadDirectory, distfiles);
                if (Files.notExists(partial, LinkOption.NOFOLLOW_LINKS)
                        && !distfile.fetchRestricted() && DistfileIntegrity.hasSupportedChecksum(distfile)) {
                    partial = RuyiDistfileDownloader.legacyPartialPath(distfile, downloadDirectory, distfiles);
                }
                if (partial != null && Files.isRegularFile(partial, LinkOption.NOFOLLOW_LINKS)) {
                    long partialBytes = Files.size(partial);
                    if (distfileSize == null || partialBytes <= distfileSize) {
                        cachedBytes += partialBytes;
                        partialCachePresent = partialCachePresent || partialBytes > 0L;
                    }
                }
            }
        }

        ImageCacheStatus.State state;
        if (cachedDistfiles == distfiles.size()) {
            state = ImageCacheStatus.State.COMPLETE;
        } else if (manualDownloadRequired) {
            state = ImageCacheStatus.State.MANUAL_REQUIRED;
        } else if (cachedDistfiles > 0 || partialCachePresent) {
            state = ImageCacheStatus.State.PARTIAL;
        } else {
            state = ImageCacheStatus.State.EMPTY;
        }

        ImageCacheStatus status = new ImageCacheStatus(
                state,
                cachedDistfiles,
                distfiles.size(),
                cachedBytes,
                totalBytesKnown ? expectedBytes : null);
        LOGGER.atDebug().log(() -> "Image cache status. atom="
                + image.atom()
                + ", state="
                + status.state()
                + ", cachedDistfiles="
                + status.cachedDistfiles()
                + ", totalDistfiles="
                + status.totalDistfiles()
                + ", cachedBytes="
                + status.cachedBytes());
        return status;
    }

    /// Resolves the download cache directory for one image.
    ///
    /// @param image image entry.
    /// @return download cache directory.
    private Path downloadDirectory(ImageEntry image) {
        return downloadDirectory(directories.cacheDirectory(), image);
    }

    /// Resolves the download cache directory for one image below a given cache root.
    ///
    /// @param root cache root, normally the physical root captured for the operation.
    /// @param image image entry.
    /// @return download cache directory.
    private static Path downloadDirectory(Path root, ImageEntry image) {
        return root
                .resolve("downloads")
                .resolve(image.repoId())
                .resolve(image.category())
                .resolve(image.name())
                .resolve(image.version());
    }

    /// Resolves the physical cache root once for a locked operation.
    ///
    /// Uses the same physical cache root for locks, downloads, and artifacts.
    ///
    /// @return physical cache root.
    /// @throws IOException when the cache root cannot be created or resolved.
    private Path physicalCacheRoot() throws IOException {
        Path configured = directories.cacheDirectory();
        Files.createDirectories(configured);
        return configured.toRealPath();
    }

    /// Reads all provisionable image manifests from one repository.
    ///
    /// @param metadata repository metadata.
    /// @param onlyCombo filter on combo manifests, or null to resolve every combo.
    /// @return immutable image entries.
    /// @throws IOException when package manifests cannot be read.
    private static @Unmodifiable List<ImageEntry> readRepositoryImages(
            RuyiRepositoryMetadata metadata, DirectoryStream.@Nullable Filter<Path> onlyCombo) throws IOException {
        @Nullable Path packageRoot = resolvePackageRoot(metadata.root());
        if (packageRoot == null) {
            LOGGER.atInfo().log(() -> "Repository has no package metadata root. repo=" + metadata.id() + ", root=" + metadata.root());
            return List.of();
        }

        @Unmodifiable List<String> deviceIds = readDeviceIds(metadata.root());
        @Unmodifiable Map<String, @Unmodifiable Map<String, String>> repoMessages =
                readRepoMessages(metadata.root().resolve("messages.toml"));
        LOGGER.atInfo().log(() -> "Reading repository images. repo="
                + metadata.id()
                + ", packageRoot="
                + packageRoot
                + ", deviceIds="
                + deviceIds.size());
        ArrayList<ImageEntry> result = new ArrayList<>();
        try (var categories = Files.newDirectoryStream(packageRoot, RuyiImageCatalogService::directoryExists)) {
            for (Path categoryPath : categories) {
                readCategory(metadata, categoryPath, deviceIds, repoMessages, result);
            }
        }
        @Unmodifiable List<ImageEntry> packageImages = List.copyOf(result);
        readImageCombos(metadata, deviceIds, packageImages, result, onlyCombo);
        LOGGER.atInfo().log(() -> "Repository image manifests read. repo=" + metadata.id() + ", images=" + result.size());
        return List.copyOf(result);
    }

    /// Resolves the package metadata root.
    ///
    /// @param repositoryRoot repository root.
    /// @return package root, or null when no package root exists.
    private static @Nullable Path resolvePackageRoot(Path repositoryRoot) throws IOException {
        Path packages = repositoryRoot.resolve("packages");
        if (directoryExists(packages)) {
            return packages;
        }

        Path manifests = repositoryRoot.resolve("manifests");
        return directoryExists(manifests) ? manifests : null;
    }

    /// Reads known Ruyi device ids from repository entity metadata.
    ///
    /// @param repositoryRoot repository root.
    /// @return immutable device ids sorted by longest match first.
    /// @throws IOException when device metadata cannot be read.
    private static @Unmodifiable List<String> readDeviceIds(Path repositoryRoot) throws IOException {
        Path deviceRoot = repositoryRoot.resolve("entities").resolve("device");
        if (!directoryExists(deviceRoot)) {
            return List.of();
        }

        HashSet<String> seen = new HashSet<>();
        ArrayList<String> result = new ArrayList<>();
        try (var files = Files.newDirectoryStream(deviceRoot, "*.toml")) {
            for (Path file : files) {
                @Nullable String id = readDeviceId(file);
                if (id != null && seen.add(id)) {
                    result.add(id);
                }
            }
        }
        result.sort(Comparator
                .<String>comparingInt(RuyiImageCatalogService::fragmentCount)
                .thenComparingInt(String::length)
                .reversed());
        return List.copyOf(result);
    }

    /// Reads one device id from an entity file.
    ///
    /// @param path entity file path.
    /// @return device id, or null when absent.
    /// @throws IOException when the entity file cannot be parsed.
    private static @Nullable String readDeviceId(Path path) throws IOException {
        TomlParseResult entity = parseToml(path);
        @Nullable TomlTable device = entity.getTable("device");
        if (device == null) {
            return null;
        }

        @Nullable String id = device.getString("id");
        return id == null || id.isBlank() ? null : id;
    }

    /// Counts hyphen-separated fragments in an id.
    ///
    /// @param id id to inspect.
    /// @return fragment count.
    private static int fragmentCount(String id) {
        int count = 1;
        for (int i = 0; i < id.length(); i++) {
            if (id.charAt(i) == '-') {
                count++;
            }
        }
        return count;
    }

    /// Reads all package manifests under one category.
    ///
    /// @param metadata repository metadata.
    /// @param categoryPath category path.
    /// @param deviceIds known device ids.
    /// @param repoMessages message templates shared by this repository load.
    /// @param result mutable output list.
    /// @throws IOException when manifests cannot be read.
    private static void readCategory(
            RuyiRepositoryMetadata metadata,
            Path categoryPath,
            @Unmodifiable List<String> deviceIds,
            @Unmodifiable Map<String, @Unmodifiable Map<String, String>> repoMessages,
            ArrayList<ImageEntry> result) throws IOException {
        String category = categoryPath.getFileName().toString();
        try (var packages = Files.newDirectoryStream(categoryPath, RuyiImageCatalogService::directoryExists)) {
            for (Path packagePath : packages) {
                readPackage(metadata, category, packagePath, deviceIds, repoMessages, result);
            }
        }
    }

    /// Reads all versions of one package.
    ///
    /// @param metadata repository metadata.
    /// @param category package category.
    /// @param packagePath package path.
    /// @param deviceIds known device ids.
    /// @param repoMessages message templates shared by this repository load.
    /// @param result mutable output list.
    /// @throws IOException when manifests cannot be read.
    private static void readPackage(
            RuyiRepositoryMetadata metadata,
            String category,
            Path packagePath,
            @Unmodifiable List<String> deviceIds,
            @Unmodifiable Map<String, @Unmodifiable Map<String, String>> repoMessages,
            ArrayList<ImageEntry> result) throws IOException {
        String name = packagePath.getFileName().toString();
        try (var versions = Files.newDirectoryStream(packagePath, "*.toml")) {
            for (Path manifestPath : versions) {
                String fileName = manifestPath.getFileName().toString();
                if (!startsWithDigit(fileName)) {
                    continue;
                }

                String version = fileName.substring(0, fileName.length() - ".toml".length());
                @Nullable ImageEntry image = readImageManifest(
                        metadata, category, name, version, manifestPath, deviceIds, repoMessages);
                if (image != null) {
                    result.add(image);
                }
            }
        }
    }

    /// Reads image-combo entities and appends resolved combo entries.
    ///
    /// @param metadata repository metadata.
    /// @param deviceIds known device ids.
    /// @param packageImages package image entries available for combo resolution.
    /// @param result mutable output list.
    /// @param onlyCombo filter on combo manifests, or null to include every combo.
    /// @throws IOException when combo entities cannot be read.
    private static void readImageCombos(
            RuyiRepositoryMetadata metadata,
            @Unmodifiable List<String> deviceIds,
            @Unmodifiable List<ImageEntry> packageImages,
            ArrayList<ImageEntry> result, DirectoryStream.@Nullable Filter<Path> onlyCombo) throws IOException {
        Path comboRoot = metadata.root().resolve("entities").resolve("image-combo");
        if (!directoryExists(comboRoot)) {
            return;
        }

        int beforeCount = result.size();
        try (var files = Files.newDirectoryStream(comboRoot, "*.toml")) {
            for (Path comboPath : files) {
                if (onlyCombo != null && !onlyCombo.accept(comboPath)) {
                    continue;
                }
                @Nullable ImageEntry combo = readImageCombo(metadata, comboPath, deviceIds, packageImages);
                if (combo != null) {
                    result.add(combo);
                }
            }
        }
        int addedCount = result.size() - beforeCount;
        LOGGER.atInfo().log(() -> "Repository image combos read. repo=" + metadata.id() + ", combos=" + addedCount);
    }

    /// Reads one image-combo entity.
    ///
    /// @param metadata repository metadata.
    /// @param comboPath combo entity path.
    /// @param deviceIds known device ids.
    /// @param packageImages package image entries available for combo resolution.
    /// @return combo image entry, or null when incomplete.
    /// @throws IOException when the combo entity cannot be parsed.
    private static @Nullable ImageEntry readImageCombo(
            RuyiRepositoryMetadata metadata,
            Path comboPath,
            @Unmodifiable List<String> deviceIds,
            @Unmodifiable List<ImageEntry> packageImages) throws IOException {
        TomlParseResult entity = parseToml(comboPath);
        @Nullable TomlTable combo = entity.getTable("image-combo");
        if (combo == null) {
            return null;
        }

        @Unmodifiable List<String> packageAtoms = readStringArray(combo.getArray("package_atoms"));
        if (packageAtoms.isEmpty()) {
            return null;
        }

        ArrayList<ImageEntry> selectedImages = new ArrayList<>();
        for (String packageAtom : packageAtoms) {
            @Nullable ImageEntry packageImage = resolvePackageAtom(packageImages, packageAtom);
            if (packageImage == null) {
                LOGGER.atWarn().log(() -> "Skipping image combo with unresolved package atom. combo="
                        + comboPath
                        + ", packageAtom="
                        + packageAtom);
                return null;
            }
            selectedImages.add(packageImage);
        }

        ArrayList<ImageComponent> components = new ArrayList<>();
        for (ImageEntry image : selectedImages) {
            if (image.components().isEmpty()) {
                return null;
            }
            components.add(image.components().getFirst());
        }
        components.sort(Comparator
                .comparingInt((ImageComponent component) -> ProvisionStrategies.priority(component.strategy()))
                .reversed());

        LinkedHashMap<String, String> partitionMap = new LinkedHashMap<>();
        for (ImageComponent component : components) {
            for (Map.Entry<String, String> partition : component.partitionMap().entrySet()) {
                if (partitionMap.putIfAbsent(partition.getKey(), partition.getValue()) != null) {
                    LOGGER.atWarn().log(() -> "Skipping image combo with duplicate partition. combo="
                            + comboPath
                            + ", partition="
                            + partition.getKey());
                    return null;
                }
            }
        }
        if (partitionMap.isEmpty()) {
            return null;
        }

        @Nullable List<RuyiDistfile> distfiles = mergeComponentDistfiles(comboPath, components);
        if (distfiles == null) {
            return null;
        }

        ImageEntry firstPackage = selectedImages.getFirst();
        String name = comboName(comboPath);
        String version = firstPackage.version();
        @Nullable String displayName = combo.getString("display_name");
        List<ImageTarget> targets = new ArrayList<>();
        for (DeviceNameParts relatedDevice : readRelatedDeviceNames(entity)) {
            String manufacturer = DEVICE_MANUFACTURERS.getOrDefault(
                    firstFragment(relatedDevice.deviceId()), firstPackage.targets().getFirst().manufacturer());
            targets.add(new ImageTarget(manufacturer, relatedDevice.deviceId(), relatedDevice.variant()));
        }
        if (targets.isEmpty()) {
            @Nullable DeviceNameParts parsedDevice = parseDeviceName("board-image", firstPackage.name(), deviceIds);
            ImageTarget fallback = firstPackage.targets().getFirst();
            targets.add(parsedDevice == null ? fallback : new ImageTarget(
                    DEVICE_MANUFACTURERS.getOrDefault(firstFragment(parsedDevice.deviceId()), fallback.manufacturer()),
                    parsedDevice.deviceId(), parsedDevice.variant()));
        }

        String strategy = components.getFirst().strategy();
        StrategySupport support = components.stream()
                .allMatch(component -> ProvisionStrategies.canCombine(strategy, component.strategy()))
                ? StrategySupport.SUPPORTED
                : StrategySupport.UNKNOWN;
        String atom = "image-combo/" + name + "(" + version + ")";
        return new ImageEntry(
                metadata.id(),
                "image-combo",
                name,
                version,
                null,
                atom,
                displayName == null || displayName.isBlank() ? "image-combo/" + name : displayName,
                targets,
                strategy,
                partitionMap,
                distfiles,
                support,
                components);
    }

    /// Merges component distfiles while rejecting ambiguous cache file names.
    ///
    /// @param comboPath combo entity path.
    /// @param components image components.
    /// @return merged distfiles, or null when a file name has conflicting declarations.
    private static @Nullable @Unmodifiable List<RuyiDistfile> mergeComponentDistfiles(
            Path comboPath,
            @Unmodifiable List<ImageComponent> components) {
        LinkedHashMap<String, RuyiDistfile> result = new LinkedHashMap<>();
        for (ImageComponent component : components) {
            for (RuyiDistfile distfile : component.distfiles()) {
                @Nullable RuyiDistfile previous = result.putIfAbsent(distfile.name(), distfile);
                if (previous != null && !previous.equals(distfile)) {
                    LOGGER.atWarn().log(() -> "Skipping image combo with conflicting distfile name. combo="
                            + comboPath
                            + ", distfile="
                            + distfile.name()
                            + ", component="
                            + component.atom());
                    return null;
                }
            }
        }
        return List.copyOf(result.values());
    }

    /// Resolves a package atom against package image entries.
    ///
    /// @param packageImages package image entries.
    /// @param atom package atom from an image combo.
    /// @return resolved image, or null when none matches.
    private static @Nullable ImageEntry resolvePackageAtom(
            @Unmodifiable List<ImageEntry> packageImages,
            String atom) {
        String normalizedAtom = atom.startsWith("pkg:") ? atom.substring("pkg:".length()) : atom;
        return RuyiImageSelector.find(new ImageCatalog(packageImages), normalizedAtom);
    }

    /// Returns the image-combo entity name from a file path.
    ///
    /// @param comboPath combo entity path.
    /// @return combo entity name.
    private static String comboName(Path comboPath) {
        String fileName = comboPath.getFileName().toString();
        return fileName.endsWith(".toml") ? fileName.substring(0, fileName.length() - ".toml".length()) : fileName;
    }

    /// Reads all valid direct device and device-variant associations from a combo entity.
    ///
    /// @param entity combo entity.
    /// @return immutable device associations in encounter order.
    private static @Unmodifiable List<DeviceNameParts> readRelatedDeviceNames(TomlTable entity) {
        @Nullable TomlArray related = entity.getArray("related");
        if (related == null) {
            return List.of();
        }

        List<DeviceNameParts> devices = new ArrayList<>();
        for (int i = 0; i < related.size(); i++) {
            Object value = related.get(i);
            if (!(value instanceof String text)) {
                continue;
            }

            if (text.startsWith("device-variant:")) {
                String deviceVariant = text.substring("device-variant:".length());
                int separator = deviceVariant.indexOf('@');
                if (separator > 0 && separator < deviceVariant.length() - 1) {
                    devices.add(new DeviceNameParts(
                            deviceVariant.substring(0, separator),
                            deviceVariant.substring(separator + 1)));
                }
            } else if (text.startsWith("device:")) {
                String device = text.substring("device:".length());
                if (!device.isBlank()) {
                    devices.add(new DeviceNameParts(device, "generic"));
                }
            }
        }
        return List.copyOf(devices);
    }

    /// Reads one provisionable image manifest.
    ///
    /// @param metadata repository metadata.
    /// @param category package category.
    /// @param name package name.
    /// @param version package version.
    /// @param manifestPath manifest path.
    /// @param deviceIds known device ids.
    /// @param repoMessages message templates shared by this repository load.
    /// @return image entry, or null when the package is not provisionable.
    /// @throws IOException when the manifest cannot be parsed.
    private static @Nullable ImageEntry readImageManifest(
            RuyiRepositoryMetadata metadata,
            String category,
            String name,
            String version,
            Path manifestPath,
            @Unmodifiable List<String> deviceIds,
            @Unmodifiable Map<String, @Unmodifiable Map<String, String>> repoMessages) throws IOException {
        TomlParseResult manifest = parseToml(manifestPath);
        @Nullable TomlTable provisionable = manifest.getTable("provisionable");
        if (provisionable == null || !hasProvisionableKind(manifest)) {
            return null;
        }

        @Nullable String strategy = provisionable.getString("strategy");
        if (strategy == null || strategy.isBlank()) {
            return null;
        }

        @Nullable TomlTable partitionMapTable = provisionable.getTable("partition_map");
        if (partitionMapTable == null || partitionMapTable.isEmpty()) {
            return null;
        }

        @Unmodifiable Map<String, String> partitionMap = readStringMap(partitionMapTable);
        @Unmodifiable List<RuyiDistfile> distfiles = readDistfiles(metadata, manifest, repoMessages);
        @Nullable String slug = readSlug(manifest);
        String displayName = readDisplayName(manifest, category, name, version);
        @Nullable DeviceNameParts deviceName = parseDeviceName(category, name, deviceIds);
        String boardName = deriveBoardName(category, name, deviceName);
        String manufacturer = deriveManufacturer(category, name, manifest, metadata.id(), deviceName);
        String atom = category + "/" + name + "(" + version + ")";
        return new ImageEntry(
                metadata.id(),
                category,
                name,
                version,
                slug,
                atom,
                displayName,
                manufacturer,
                boardName,
                deriveVariantName(category, name, deviceName),
                strategy,
                partitionMap,
                distfiles,
                ProvisionStrategies.classify(strategy));
    }

    /// Checks whether a manifest declares the provisionable package kind.
    ///
    /// @param manifest package manifest.
    /// @return whether the manifest has the provisionable package kind.
    private static boolean hasProvisionableKind(TomlTable manifest) {
        @Nullable TomlArray kinds = manifest.getArray("kind");
        if (kinds == null) {
            return manifest.getTable("provisionable") != null;
        }

        for (int i = 0; i < kinds.size(); i++) {
            Object value = kinds.get(i);
            if ("provisionable".equals(value)) {
                return true;
            }
        }
        return manifest.getTable("provisionable") != null;
    }

    /// Reads distfile declarations.
    ///
    /// @param metadata repository metadata.
    /// @param manifest package manifest.
    /// @param repoMessages message templates shared by this repository load.
    /// @return immutable distfile list.
    private static @Unmodifiable List<RuyiDistfile> readDistfiles(
            RuyiRepositoryMetadata metadata,
            TomlTable manifest,
            @Unmodifiable Map<String, @Unmodifiable Map<String, String>> repoMessages) {
        @Nullable TomlArray array = manifest.getArray("distfiles");
        if (array == null) {
            return List.of();
        }

        ArrayList<RuyiDistfile> result = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            Object value = array.get(i);
            if (!(value instanceof TomlTable table)) {
                continue;
            }

            @Nullable String name = table.getString("name");
            if (name == null || name.isBlank()) {
                continue;
            }

            @Unmodifiable Set<String> restricts = readRestricts(table);
            @Unmodifiable List<String> declaredUrls = readStringArray(table.getArray("urls"));
            @Nullable Long size = table.getLong("size");
            @Nullable TomlTable checksumsTable = table.getTable("checksums");
            @Unmodifiable Map<String, String> checksums = checksumsTable == null ? Map.of() : readStringMap(checksumsTable);
            @Nullable Long stripComponents = table.getLong("strip_components");
            @Unmodifiable List<String> prefixesToUnpack = readStringArray(table.getArray("prefixes_to_unpack"));
            @Nullable RuyiFetchRestriction fetchRestriction =
                    readFetchRestriction(table.getTable("fetch_restriction"), repoMessages);
            result.add(new RuyiDistfile(
                    name,
                    metadata.resolveDistfileUrls(name, declaredUrls, restricts.contains("mirror")),
                    size,
                    checksums,
                    restricts.contains("fetch"),
                    restricts.contains("mirror"),
                    fetchRestriction,
                    stripComponents == null ? 1 : Math.toIntExact(stripComponents),
                    prefixesToUnpack,
                    table.getString("unpack")));
        }
        return List.copyOf(result);
    }

    /// Reads a fetch restriction declaration.
    ///
    /// @param table fetch restriction table.
    /// @param repoMessages repository messages keyed by message id and language code.
    /// @return fetch restriction, or null when absent or incomplete.
    private static @Nullable RuyiFetchRestriction readFetchRestriction(
            @Nullable TomlTable table,
            @Unmodifiable Map<String, @Unmodifiable Map<String, String>> repoMessages) {
        if (table == null) {
            return null;
        }

        @Nullable String msgid = table.getString("msgid");
        if (msgid == null || msgid.isBlank()) {
            return null;
        }

        @Nullable Map<String, String> templates = repoMessages.get(msgid);
        if (templates == null || templates.isEmpty()) {
            return null;
        }

        @Nullable TomlTable paramsTable = table.getTable("params");
        @Unmodifiable Map<String, String> params = paramsTable == null ? Map.of() : readStringMap(paramsTable);
        return new RuyiFetchRestriction(templates, params);
    }

    /// Reads repository message templates.
    ///
    /// @param path messages.toml path.
    /// @return messages keyed by message id and language code.
    private static @Unmodifiable Map<String, @Unmodifiable Map<String, String>> readRepoMessages(Path path) {
        if (!Files.isRegularFile(path)) {
            return Map.of();
        }

        TomlParseResult messages;
        try {
            messages = Toml.parse(path, TomlParseOptions.sourceless());
        } catch (IOException e) {
            return Map.of();
        }
        if (messages.hasErrors() || !"v1".equals(messages.get(List.of("ruyi-repo-messages")))) {
            return Map.of();
        }

        LinkedHashMap<String, @Unmodifiable Map<String, String>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : messages.entrySet()) {
            String key = entry.getKey();
            if ("ruyi-repo-messages".equals(key)) {
                continue;
            }
            if (entry.getValue() instanceof TomlTable table) {
                @Unmodifiable Map<String, String> values = readStringMap(table);
                if (!values.isEmpty()) {
                    result.put(key, values);
                }
            }
        }
        return Map.copyOf(result);
    }

    /// Reads a restrict field that may be either a string or a string array.
    ///
    /// @param table distfile table.
    /// @return immutable restrict set.
    private static @Unmodifiable Set<String> readRestricts(TomlTable table) {
        Object value = table.get("restrict");
        if (value instanceof String text) {
            return Set.of(text);
        }

        if (value instanceof TomlArray array) {
            return Set.copyOf(readStringArray(array));
        }

        return Set.of();
    }

    /// Reads a string array.
    ///
    /// @param array TOML array.
    /// @return immutable string list.
    private static @Unmodifiable List<String> readStringArray(@Nullable TomlArray array) {
        if (array == null) {
            return List.of();
        }

        ArrayList<String> result = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            Object value = array.get(i);
            if (value instanceof String text) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    /// Reads a string map from a TOML table.
    ///
    /// @param table TOML table.
    /// @return immutable string map.
    private static @Unmodifiable Map<String, String> readStringMap(TomlTable table) {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        for (String key : table.keySet()) {
            Object value = table.get(key);
            if (value instanceof String text) {
                result.put(key, text);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    /// Reads a display name from manifest metadata.
    ///
    /// @param manifest package manifest.
    /// @param category package category.
    /// @param name package name.
    /// @param version package version.
    /// @return human-readable display name.
    private static String readDisplayName(TomlTable manifest, String category, String name, String version) {
        @Nullable TomlTable metadata = manifest.getTable("metadata");
        if (metadata != null) {
            @Nullable String description = metadata.getString("desc");
            if (description != null && !description.isBlank()) {
                return description;
            }
        }

        return category + "/" + name + " " + version;
    }

    /// Derives the target board manufacturer.
    ///
    /// @param category package category.
    /// @param name package name.
    /// @param manifest package manifest.
    /// @param fallback fallback manufacturer name.
    /// @param deviceName parsed device name from entity metadata.
    /// @return manufacturer name.
    private static String deriveManufacturer(
            String category,
            String name,
            TomlTable manifest,
            String fallback,
            @Nullable DeviceNameParts deviceName) {
        if (deviceName != null) {
            @Nullable String manufacturer = DEVICE_MANUFACTURERS.get(firstFragment(deviceName.deviceId()));
            if (manufacturer != null) {
                return manufacturer;
            }
        }

        if ("board-image".equals(category)) {
            String[] fragments = name.split("-");
            int vendorIndex = deviceVendorIndex(fragments);
            if (vendorIndex >= 0) {
                @Nullable String manufacturer = DEVICE_MANUFACTURERS.get(fragments[vendorIndex]);
                if (manufacturer != null) {
                    return manufacturer;
                }
            }
        }

        return readPackageVendor(manifest, fallback);
    }

    /// Reads the package vendor name from manifest metadata.
    ///
    /// @param manifest package manifest.
    /// @param fallback fallback vendor name.
    /// @return package vendor name.
    private static String readPackageVendor(TomlTable manifest, String fallback) {
        @Nullable TomlTable metadata = manifest.getTable("metadata");
        if (metadata != null) {
            @Nullable TomlTable vendor = metadata.getTable("vendor");
            if (vendor != null) {
                @Nullable String name = vendor.getString("name");
                if (name != null && !name.isBlank()) {
                    return name;
                }
            }
        }

        @Nullable TomlTable vendor = manifest.getTable("vendor");
        if (vendor != null) {
            @Nullable String name = vendor.getString("name");
            if (name != null && !name.isBlank()) {
                return name;
            }
        }

        return fallback;
    }

    /// Reads a deprecated package slug from manifest metadata.
    ///
    /// @param manifest package manifest.
    /// @return slug, or null when absent.
    private static @Nullable String readSlug(TomlTable manifest) {
        @Nullable TomlTable metadata = manifest.getTable("metadata");
        if (metadata != null) {
            @Nullable String slug = metadata.getString("slug");
            if (slug != null && !slug.isBlank()) {
                return slug;
            }
        }

        @Nullable String legacySlug = manifest.getString("slug");
        return legacySlug == null || legacySlug.isBlank() ? null : legacySlug;
    }

    /// Derives a board label from Ruyi image naming conventions.
    ///
    /// @param category package category.
    /// @param name package name.
    /// @param deviceName parsed device name from entity metadata.
    /// @return board label.
    private static String deriveBoardName(String category, String name, @Nullable DeviceNameParts deviceName) {
        if (!"board-image".equals(category)) {
            return name;
        }
        if (deviceName != null) {
            return deviceName.deviceId();
        }

        String[] fragments = name.split("-");
        int vendorIndex = deviceVendorIndex(fragments);
        if (vendorIndex >= 0) {
            return joinFragments(fragments, vendorIndex, deviceEndIndex(fragments, vendorIndex));
        }
        return name;
    }

    /// Derives a variant label from Ruyi image naming conventions.
    ///
    /// @param category package category.
    /// @param name package name.
    /// @param deviceName parsed device name from entity metadata.
    /// @return variant label.
    private static String deriveVariantName(String category, String name, @Nullable DeviceNameParts deviceName) {
        if (deviceName != null) {
            return deviceName.variant();
        }

        String[] fragments = name.split("-");
        int vendorIndex = "board-image".equals(category) ? deviceVendorIndex(fragments) : -1;
        if (vendorIndex >= 0
                && deviceEndIndex(fragments, vendorIndex) < fragments.length) {
            return fragments[fragments.length - 1];
        }
        if (fragments.length >= 4 && isVariantFragment(fragments[fragments.length - 1])) {
            return fragments[fragments.length - 1];
        }
        return "generic";
    }

    /// Parses the device id and variant from a board-image package name.
    ///
    /// @param category package category.
    /// @param name package name.
    /// @param deviceIds known device ids sorted by longest match first.
    /// @return parsed device name, or null when no known device id matches.
    private static @Nullable DeviceNameParts parseDeviceName(
            String category,
            String name,
            @Unmodifiable List<String> deviceIds) {
        if (!"board-image".equals(category)) {
            return null;
        }

        for (String deviceId : deviceIds) {
            @Nullable DeviceNameParts deviceName = matchDeviceId(name, deviceId);
            if (deviceName != null) {
                return deviceName;
            }
        }
        return null;
    }

    /// Matches one device id in a board-image package name.
    ///
    /// @param name package name.
    /// @param deviceId device id to match.
    /// @return parsed device name, or null when the device id is not present.
    private static @Nullable DeviceNameParts matchDeviceId(String name, String deviceId) {
        if (name.equals(deviceId)) {
            return new DeviceNameParts(deviceId, "generic");
        }

        String marker = "-" + deviceId;
        int fromIndex = 0;
        while (fromIndex < name.length()) {
            int markerIndex = name.indexOf(marker, fromIndex);
            if (markerIndex < 0) {
                return null;
            }

            int deviceStart = markerIndex + 1;
            int deviceEnd = deviceStart + deviceId.length();
            if (deviceEnd == name.length()) {
                return new DeviceNameParts(deviceId, "generic");
            }
            if (name.charAt(deviceEnd) == '-') {
                String variant = name.substring(deviceEnd + 1);
                if (!variant.isBlank()) {
                    return new DeviceNameParts(deviceId, variant);
                }
            }
            fromIndex = markerIndex + 1;
        }
        return null;
    }

    /// Returns the first hyphen-separated fragment.
    ///
    /// @param text text to inspect.
    /// @return first fragment.
    private static String firstFragment(String text) {
        int hyphen = text.indexOf('-');
        return hyphen < 0 ? text : text.substring(0, hyphen);
    }

    /// Finds the vendor id fragment in a board-image package name.
    ///
    /// @param fragments package name fragments.
    /// @return fragment index, or -1 when no known vendor id is present.
    private static int deviceVendorIndex(String @Unmodifiable [] fragments) {
        for (int i = 0; i < fragments.length; i++) {
            if (DEVICE_MANUFACTURERS.containsKey(fragments[i])) {
                return i;
            }
        }
        return -1;
    }

    /// Returns the exclusive device-id end index in package name fragments.
    ///
    /// @param fragments package name fragments.
    /// @param vendorIndex index of the device vendor fragment.
    /// @return exclusive device-id end index.
    private static int deviceEndIndex(String @Unmodifiable [] fragments, int vendorIndex) {
        if (fragments.length - vendorIndex >= 3 && isVariantFragment(fragments[fragments.length - 1])) {
            return fragments.length - 1;
        }
        return fragments.length;
    }

    /// Returns whether one package-name fragment is a known compact variant marker.
    ///
    /// @param fragment package-name fragment.
    /// @return whether the fragment is a variant marker.
    private static boolean isVariantFragment(String fragment) {
        return fragment.matches("[0-9]+g");
    }

    /// Joins package name fragments with hyphens.
    ///
    /// @param fragments package name fragments.
    /// @param start inclusive start index.
    /// @param end exclusive end index.
    /// @return joined fragment range.
    private static String joinFragments(String @Unmodifiable [] fragments, int start, int end) {
        StringBuilder builder = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (builder.length() > 0) {
                builder.append('-');
            }
            builder.append(fragments[i]);
        }
        return builder.toString();
    }

    /// Device and variant parsed from a board-image package name.
    ///
    /// @param deviceId Ruyi device id.
    /// @param variant package variant, or `generic` when absent.
    @NotNullByDefault
    private record DeviceNameParts(String deviceId, String variant) {
    }

    /// Checks whether a file name starts with a digit.
    ///
    /// @param fileName file name.
    /// @return whether the file name starts with a digit.
    private static boolean startsWithDigit(String fileName) {
        return !fileName.isEmpty() && Character.isDigit(fileName.charAt(0));
    }

    /// Parses a TOML file and reports syntax errors.
    ///
    /// @param path TOML file path.
    /// @return TOML parse result.
    /// @throws IOException when the file cannot be read or parsed.
    private static TomlParseResult parseToml(Path path) throws IOException {
        TomlParseResult result = Toml.parse(path, TomlParseOptions.sourceless());
        if (result.hasErrors()) {
            LOGGER.atWarn().log(() -> "TOML parse failed. path=" + path + ", errors=" + result.errors().size());
            StringBuilder builder = new StringBuilder(SdkMessages.get("core.toml.parseFailed", path));
            for (TomlParseError error : result.errors()) {
                builder.append(System.lineSeparator()).append(error);
            }
            throw new IOException(builder.toString());
        }
        return result;
    }
}
