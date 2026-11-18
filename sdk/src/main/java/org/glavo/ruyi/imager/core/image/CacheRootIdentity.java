// Copyright (c) 2026 Glavo
// SPDX-License-Identifier: MPL-2.0

package org.glavo.ruyi.imager.core.image;

import org.glavo.ruyi.imager.core.ProgressReporter;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystemException;
import java.nio.file.Path;

/// Physical cache identity shared between version leases and path-based I/O.
@NotNullByDefault
public final class CacheRootIdentity {
    /// Physical path of the cache root.
    private final Path path;

    /// Directory identity captured before taking leases.
    private final Object identity;

    /// Binds an existing cache root for an operation that will open files by name.
    public CacheRootIdentity(Path path) throws IOException {
        this.path = path.toRealPath();
        this.identity = CacheTreeRemoval.lockParentIdentity(this.path, Path.of(".selection"));
    }

    /// Returns the physical cache path.
    public Path path() {
        return path;
    }

    /// Supplies the identity expected by bound cache operations.
    Object identity() {
        return identity;
    }

    /// Rejects replacement of the captured cache root.
    public void verify() throws IOException {
        if (!identity.equals(CacheTreeRemoval.lockParentIdentity(path, Path.of(".selection")))) {
            throw new FileSystemException(path.toString(), null, "Cache root identity changed");
        }
    }

    /// Verifies the cache path around delegated flash callbacks that may precede source reopens.
    public ProgressReporter checking(ProgressReporter reporter) {
        return event -> {
            try {
                verify();
                reporter.report(event);
                verify();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        };
    }
}
