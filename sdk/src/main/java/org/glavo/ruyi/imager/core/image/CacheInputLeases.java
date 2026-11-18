// Copyright (c) 2026 Glavo
// SPDX-License-Identifier: MPL-2.0

package org.glavo.ruyi.imager.core.image;

import org.glavo.ruyi.imager.core.SdkMessages;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/// Holds the distinct managed versions that supply or receive files during one operation.
@NotNullByDefault
final class CacheInputLeases implements AutoCloseable {
    /// Resolved sources in caller order, to avoid following a different alias after taking leases.
    private final @Unmodifiable List<Path> inputs;

    /// Root identity shared by the locks and the caller's I/O.
    private final CacheRootIdentity root;

    /// Leases in acquisition order.
    private final List<CacheLock> locks = new ArrayList<>();

    /// Creates the guard for an already resolved input list.
    private CacheInputLeases(CacheRootIdentity root, @Unmodifiable List<Path> inputs) {
        this.root = root;
        this.inputs = inputs;
    }

    /// Locks the target and every source version in stable lease-key order.
    static CacheInputLeases acquire(Path root, Path target, List<Path> inputs) throws IOException {
        return acquire(new CacheRootIdentity(root), target, inputs);
    }

    /// Locks versions resolved from a previously captured root.
    static CacheInputLeases acquire(CacheRootIdentity rootIdentity, Path target, List<Path> inputs) throws IOException {
        Path root = rootIdentity.path();
        rootIdentity.verify();
        List<Path> resolved = new ArrayList<>(inputs.size());
        List<Path> versions = new ArrayList<>();
        versions.add(root.relativize(target));
        for (Path path : inputs) {
            Path source = path.toRealPath();
            resolved.add(source);
            versions.addAll(sourceVersions(root, source));
        }

        var leases = new CacheInputLeases(rootIdentity, List.copyOf(resolved));
        try {
            if (versions.size() == 1) {
                leases.acquireVersion(root, versions.iterator().next());
            } else {
                var ordered = new TreeMap<String, Path>();
                for (Path version : versions) {
                    ordered.putIfAbsent(CacheTreeRemoval.versionLeaseKey(root, version, rootIdentity.identity()).toString(), version);
                }
                for (Path version : ordered.values()) {
                    leases.acquireVersion(root, version);
                }
            }
            rootIdentity.verify();
            return leases;
        } catch (IOException | RuntimeException | Error failure) {
            try {
                leases.close();
            } catch (IOException releaseFailure) {
                failure.addSuppressed(releaseFailure);
            }
            throw failure;
        }
    }

    /// Returns the compatibility lock for a source in one of the managed trees.
    private static List<Path> sourceVersions(Path root, Path source) throws IOException {
        @Nullable Path managed = ImageCacheService.resolveCacheTreeSource(root, source);
        if (managed == null) {
            return List.of();
        }
        Path relative = root.relativize(managed);
        if (relative.getNameCount() < 6) {
            return List.of();
        }
        Path packagePath = relative.subpath(1, 4);
        String version = relative.getName(4).toString();
        Path downloads = root.getFileSystem().getPath("downloads").resolve(packagePath);
        Path literal = downloads.resolve(version + ".lock");
        if (relative.startsWith("artifacts")) {
            Path directory = ImageCacheService.artifactDirectorySpelling(root.resolve(relative.subpath(0, 5)));
            @Nullable String owner = ImageCacheService.artifactInputOwner(directory);
            if (owner != null) {
                return List.of(literal, downloads.resolve(owner + ".lock"));
            }
        }
        return List.of(literal);
    }

    /// Acquires one version without accepting a lease already held by another operation.
    private void acquireVersion(Path root, Path version) throws IOException {
        @Nullable CacheLock lock = CacheTreeRemoval.acquireVersion(root, version, this.root.identity());
        if (lock == null) {
            throw new IOException(SdkMessages.get("core.local.cacheBusy"));
        }
        locks.add(lock);
    }

    /// Returns a physical input only if it still resolves to an input protected by this lease set.
    Path verifiedInput(Path path) throws IOException {
        root.verify();
        Path physical = path.toRealPath();
        if (!physical.getParent().toString().equals(path.getParent().toRealPath().toString())
                && inputs.stream().noneMatch(input -> input.toString().equals(physical.toString()))) {
            throw new IOException("Cache input identity changed: " + path);
        }
        return physical;
    }

    /// Returns the captured root used by the leases.
    CacheRootIdentity root() {
        return root;
    }

    /// Returns the paths corresponding to the original inputs in the same order.
    @Unmodifiable List<Path> inputs() {
        return inputs;
    }

    /// Releases all acquired leases, even when closing an earlier lease fails.
    @Override
    public void close() throws IOException {
        @Nullable IOException failure = null;
        for (CacheLock lease : locks.reversed()) {
            try {
                lease.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
