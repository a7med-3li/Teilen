package com.backend.item.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * Blobs on local disk, one file per item, named after the item id.
 * <p>
 * The size cap is enforced while copying, never by trusting a header: a client can claim any
 * length it likes, so the bytes are counted as they go and the write is aborted the moment the
 * budget is gone. A rejected upload leaves nothing behind.
 */
@Component
public class BlobStore {

    private final Path root;
    private final long maxBytes;

    public BlobStore(@Value("${teilen.storage.blob-dir:${teilen.storage-dir:./data/blobs}}") String storageDir,
                     @Value("${teilen.max-blob-bytes:31457280}") long maxBytes) throws IOException {
        this.maxBytes = maxBytes;
        this.root = resolveDir(storageDir);
        Files.createDirectories(root);
    }

    private static Path resolveDir(String dir) {
        if (dir.startsWith("~" + java.io.File.separator)) {
            dir = System.getProperty("user.home") + dir.substring(1);
        } else if (dir.equals("~")) {
            dir = System.getProperty("user.home");
        }
        return Path.of(dir).toAbsolutePath().normalize();
    }

    public record Stored(String storageRef, long sizeBytes) {
    }

    public Stored store(UUID id, InputStream in) throws IOException {
        String refName = refNameFor(id);
        Path target = root.resolve(refName).normalize();
        if (!target.startsWith(root)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad storage reference");
        }
        long total = 0;
        byte[] buffer = new byte[64 * 1024];
        try {
            Files.deleteIfExists(target);
            try (OutputStream out = Files.newOutputStream(target)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (maxBytes > 0 && total > maxBytes) {
                        throw tooLarge();
                    }
                    out.write(buffer, 0, read);
                }
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(target);
            throw e;
        }
        return new Stored(refName, total);
    }

    private String refNameFor(UUID id) {
        boolean useBlobExt = root.getFileName().toString().contains("ephemeral_blobs")
                || root.toString().contains("ephemeral_blobs");
        return useBlobExt ? id.toString() + ".blob" : id.toString();
    }

    public Path resolvePartial(String uploadId) {
        String sanitized = uploadId.replaceAll("[^a-zA-Z0-9_-]", "");
        if (sanitized.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid uploadId");
        }
        Path p = root.resolve(".part_" + sanitized).normalize();
        if (!p.startsWith(root)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid uploadId path");
        }
        return p;
    }

    public long getPartialSize(String uploadId) {
        try {
            Path p = resolvePartial(uploadId);
            return Files.exists(p) ? Files.size(p) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * Streams incoming bytes starting at {@code offset} into a staging partial file on disk.
     * Supports interrupted multi-GB LAN transfer resumption without re-uploading completed chunks.
     */
    public long storePartial(String uploadId, long offset, InputStream in) throws IOException {
        if (offset < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "negative offset");
        }
        Path part = resolvePartial(uploadId);
        byte[] buffer = new byte[64 * 1024];
        long cursor = offset;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(part.toFile(), "rw")) {
            raf.seek(offset);
            int read;
            while ((read = in.read(buffer)) != -1) {
                cursor += read;
                if (maxBytes > 0 && cursor > maxBytes) {
                    throw tooLarge();
                }
                raf.write(buffer, 0, read);
            }
            if (raf.length() > cursor) {
                raf.setLength(cursor);
            }
        }
        return cursor;
    }

    public Stored promotePartial(String uploadId, UUID finalId) throws IOException {
        Path part = resolvePartial(uploadId);
        if (!Files.exists(part)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "partial upload missing");
        }
        String refName = refNameFor(finalId);
        Path target = root.resolve(refName).normalize();
        if (!target.startsWith(root)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad storage reference");
        }
        Files.deleteIfExists(target);
        Files.move(part, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return new Stored(refName, Files.size(target));
    }

    public Path resolve(String storageRef) {
        Path resolved = root.resolve(storageRef).normalize();
        if (!resolved.startsWith(root)) {
            // never let a crafted storage_ref escape the blob directory
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad storage reference");
        }
        if (!Files.exists(resolved) && !storageRef.endsWith(".blob")) {
            Path withExt = root.resolve(storageRef + ".blob").normalize();
            if (Files.exists(withExt)) {
                return withExt;
            }
        }
        return resolved;
    }

    public boolean exists(String storageRef) {
        return Files.isRegularFile(resolve(storageRef));
    }

    public void delete(String storageRef) {
        if (storageRef == null) {
            return;
        }
        try {
            Files.deleteIfExists(resolve(storageRef));
            if (!storageRef.endsWith(".blob")) {
                Files.deleteIfExists(root.resolve(storageRef + ".blob"));
            }
        } catch (IOException e) {
            // a leftover file is not worth failing a delete over; the reaper will try again
        }
    }

    public void deleteOrphansExcept(java.util.Set<String> activeRefs) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (java.util.stream.Stream<Path> stream = Files.list(root)) {
            stream.filter(Files::isRegularFile).forEach(path -> {
                String name = path.getFileName().toString();
                String rawName = name.endsWith(".blob") ? name.substring(0, name.length() - 5) : name;
                if (!activeRefs.contains(name) && !activeRefs.contains(rawName)) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                }
            });
        } catch (IOException ignored) {
        }
    }

    public long maxBytes() {
        return maxBytes;
    }

    public record StorageStats(int fileCount, long totalBytes, long freeBytes, long diskTotalBytes) {
    }

    public StorageStats getStorageStats() {
        int count = 0;
        long totalSize = 0;
        if (Files.isDirectory(root)) {
            try (java.util.stream.Stream<Path> stream = Files.list(root)) {
                List<Path> files = stream.filter(Files::isRegularFile).toList();
                count = files.size();
                for (Path p : files) {
                    try {
                        totalSize += Files.size(p);
                    } catch (IOException ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }
        long freeBytes = root.toFile().getFreeSpace();
        long totalDisk = root.toFile().getTotalSpace();
        return new StorageStats(count, totalSize, freeBytes, totalDisk);
    }

    private ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                "file is larger than the " + (maxBytes / (1024 * 1024)) + " MB limit");
    }
}
