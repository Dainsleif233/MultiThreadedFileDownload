package top.syshub.mtfd;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import com.google.common.hash.*;
import com.mojang.logging.LogUtils;
import net.minecraft.FileUtil;
import net.minecraft.util.HttpUtil;
import org.apache.commons.io.IOUtils;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

@SuppressWarnings("UnstableApiUsage")
public class MultiThreadDownloader {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int THREAD_COUNT = 16;
    private static final int MIN_CHUNK_SIZE = 1024 * 1024; // 1MB minimum chunk size

    public static Path downloadFile(
            Path path,
            URL uRL,
            Map<String, String> map,
            HashFunction hashFunction,
            @Nullable HashCode hashCode,
            int i,
            Proxy proxy,
            HttpUtil.DownloadProgressListener downloadProgressListener
    ) {
        HttpURLConnection httpURLConnection = null;
        InputStream inputStream = null;
        downloadProgressListener.requestStart();
        Path path2;
        if (hashCode != null) {
            path2 = cachedFilePath(path, hashCode);

            try {
                if (checkExistingFile(path2, hashFunction, hashCode)) {
                    LOGGER.info("Returning cached file since actual hash matches requested");
                    downloadProgressListener.requestFinished(true);
                    updateModificationTime(path2);
                    return path2;
                }
            } catch (IOException var35) {
                LOGGER.warn("Failed to check cached file {}", path2, var35);
            }

            try {
                LOGGER.warn("Existing file {} not found or had mismatched hash", path2);
                Files.deleteIfExists(path2);
            } catch (IOException var34) {
                downloadProgressListener.requestFinished(false);
                throw new UncheckedIOException("Failed to remove existing file " + path2, var34);
            }
        } else {
            path2 = null;
        }

        Path hashCode3;
        try {
            httpURLConnection = (HttpURLConnection)uRL.openConnection(proxy);
            httpURLConnection.setInstanceFollowRedirects(true);
            map.forEach(httpURLConnection::setRequestProperty);
            inputStream = httpURLConnection.getInputStream();
            long l = httpURLConnection.getContentLengthLong();
            OptionalLong optionalLong = l != -1L ? OptionalLong.of(l) : OptionalLong.empty();
            FileUtil.createDirectoriesSafe(path);
            downloadProgressListener.downloadStart(optionalLong);
            if (optionalLong.isPresent() && optionalLong.getAsLong() > i) {
                throw new IOException("Filesize is bigger than maximum allowed (file is " + optionalLong + ", limit is " + i + ")");
            }

            if (path2 == null) {
                Path path3 = Files.createTempFile(path, "download", ".tmp");

                try {
                    HashCode hashCode3x = downloadAndHashMultiThreaded(uRL, hashFunction, i, downloadProgressListener, path3, map, proxy);
                    Path path4 = cachedFilePath(path, hashCode3x);
                    if (!checkExistingFile(path4, hashFunction, hashCode3x)) {
                        Files.move(path3, path4, StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        updateModificationTime(path4);
                    }

                    downloadProgressListener.requestFinished(true);
                    return path4;
                } finally {
                    Files.deleteIfExists(path3);
                }
            }

            HashCode hashCode2 = downloadAndHashMultiThreaded(uRL, hashFunction, i, downloadProgressListener, path2, map, proxy);
            if (!hashCode2.equals(hashCode)) {
                throw new IOException("Hash of downloaded file (" + hashCode2 + ") did not match requested (" + hashCode + ")");
            }

            downloadProgressListener.requestFinished(true);
            hashCode3 = path2;
        } catch (Throwable var36) {
            if (httpURLConnection != null) {
                InputStream inputStream2 = httpURLConnection.getErrorStream();
                if (inputStream2 != null) {
                    try {
                        LOGGER.error("HTTP response error: {}", IOUtils.toString(inputStream2, StandardCharsets.UTF_8));
                    } catch (Exception var32) {
                        LOGGER.error("Failed to read response from server");
                    }
                }
            }

            downloadProgressListener.requestFinished(false);
            throw new IllegalStateException("Failed to download file " + uRL, var36);
        } finally {
            IOUtils.closeQuietly(inputStream);
        }

        return hashCode3;
    }

    private static void updateModificationTime(Path path) {
        try {
            Files.setLastModifiedTime(path, FileTime.from(Instant.now()));
        } catch (IOException var2) {
            LOGGER.warn("Failed to update modification time of {}", path, var2);
        }
    }

    private static HashCode hashFile(Path path, HashFunction hashFunction) throws IOException {
        Hasher hasher = hashFunction.newHasher();
        OutputStream outputStream = Funnels.asOutputStream(hasher);

        try {
            InputStream inputStream = Files.newInputStream(path);

            try {
                inputStream.transferTo(outputStream);
            } catch (Throwable var9) {
                try {
                    inputStream.close();
                } catch (Throwable var8) {
                    var9.addSuppressed(var8);
                }

                throw var9;
            }

            inputStream.close();
        } catch (Throwable var10) {
            try {
                outputStream.close();
            } catch (Throwable var7) {
                var10.addSuppressed(var7);
            }

            throw var10;
        }

        outputStream.close();

        return hasher.hash();
    }

    private static boolean checkExistingFile(Path path, HashFunction hashFunction, HashCode hashCode) throws IOException {
        if (Files.exists(path)) {
            HashCode hashCode2 = hashFile(path, hashFunction);
            if (hashCode2.equals(hashCode)) {
                return true;
            }

            LOGGER.warn("Mismatched hash of file {}, expected {} but found {}", path, hashCode, hashCode2);
        }

        return false;
    }

    private static Path cachedFilePath(Path path, HashCode hashCode) {
        return path.resolve(hashCode.toString());
    }

    private static HashCode downloadAndHashMultiThreaded(
            URL url, HashFunction hashFunction, int maxSize, HttpUtil.DownloadProgressListener downloadProgressListener, Path path, Map<String, String> headers, Proxy proxy
    ) throws IOException {
        try {
            return downloadMultiThreaded(url, hashFunction, maxSize, downloadProgressListener, path, headers, proxy);
        } catch (Exception e) {
            LOGGER.warn("Multi-threaded download failed, falling back to single-threaded: {}", e.getMessage());
            return downloadSingleThreaded(url, hashFunction, maxSize, downloadProgressListener, path, headers, proxy);
        }
    }

    private static HashCode downloadMultiThreaded(
            URL url, HashFunction hashFunction, int maxSize, HttpUtil.DownloadProgressListener downloadProgressListener, Path path, Map<String, String> headers, Proxy proxy
    ) throws IOException {
        // First, get file size and check if server supports range requests
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(proxy);
        connection.setRequestMethod("HEAD");
        headers.forEach(connection::setRequestProperty);
        
        long fileSize;
        boolean supportsRanges;
        
        try {
            int responseCode = connection.getResponseCode();
            if (responseCode != 200) {
                throw new IOException("Server returned " + responseCode + " for HEAD request");
            }
            
            fileSize = connection.getContentLengthLong();
            String acceptRanges = connection.getHeaderField("Accept-Ranges");
            supportsRanges = "bytes".equalsIgnoreCase(acceptRanges);
        } finally {
            connection.disconnect();
        }
        
        if (!supportsRanges || fileSize < MIN_CHUNK_SIZE * 2) {
            throw new IOException("File size unknown, server doesn't support ranges, or file too small for multi-threading");
        }
        
        if (fileSize > maxSize) {
            throw new IOException("Filesize is bigger than maximum allowed (file is " + fileSize + ", limit is " + maxSize + ")");
        }
        
        // Calculate chunk size
        long chunkSize = Math.max(MIN_CHUNK_SIZE, fileSize / THREAD_COUNT);
        int actualThreadCount = (int) Math.min(THREAD_COUNT, (fileSize + chunkSize - 1) / chunkSize);
        
        LOGGER.info("Starting multi-threaded download with {} threads, file size: {} bytes", actualThreadCount, fileSize);
        
        // Create thread pool
        ExecutorService executor = Executors.newFixedThreadPool(actualThreadCount);
        List<Future<ChunkResult>> futures = new ArrayList<>();
        AtomicLong totalDownloaded = new AtomicLong(0);
        
        try {
            // Submit download tasks
            for (int i = 0; i < actualThreadCount; i++) {
                long start = i * chunkSize;
                long end = Math.min(start + chunkSize - 1, fileSize - 1);
                
                futures.add(executor.submit(() -> downloadChunk(url, start, end, headers, proxy, totalDownloaded, downloadProgressListener)));
            }
            
            // Collect results and write to file
            List<ChunkResult> chunks = new ArrayList<>();
            for (Future<ChunkResult> future : futures) {
                chunks.add(future.get());
            }
            
            // Sort chunks by start position
            chunks.sort(Comparator.comparingLong(c -> c.start));
            
            // Write chunks to file and calculate hash
            Hasher hasher = hashFunction.newHasher();
            try (OutputStream outputStream = Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                for (ChunkResult chunk : chunks) {
                    outputStream.write(chunk.data);
                    hasher.putBytes(chunk.data);
                }
            }
            
            return hasher.hash();
            
        } catch (InterruptedException | ExecutionException e) {
            throw new IOException("Multi-threaded download failed", e);
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
    
    private static ChunkResult downloadChunk(
            URL url, long start, long end, Map<String, String> headers, Proxy proxy, 
            AtomicLong totalDownloaded, HttpUtil.DownloadProgressListener downloadProgressListener
    ) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(proxy);
        connection.setInstanceFollowRedirects(true);
        headers.forEach(connection::setRequestProperty);
        connection.setRequestProperty("Range", "bytes=" + start + "-" + end);
        
        try (InputStream inputStream = connection.getInputStream()) {
            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int bytesRead;
            
            while ((bytesRead = inputStream.read(buffer)) != -1) {
                if (Thread.interrupted()) {
                    throw new IOException("Download interrupted");
                }
                
                outputStream.write(buffer, 0, bytesRead);
                long downloaded = totalDownloaded.addAndGet(bytesRead);
                downloadProgressListener.downloadedBytes(downloaded);
            }
            
            return new ChunkResult(start, outputStream.toByteArray());
        } finally {
            connection.disconnect();
        }
    }
    
    private static HashCode downloadSingleThreaded(
            URL url, HashFunction hashFunction, int maxSize, HttpUtil.DownloadProgressListener downloadProgressListener, Path path, Map<String, String> headers, Proxy proxy
    ) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(proxy);
        connection.setInstanceFollowRedirects(true);
        headers.forEach(connection::setRequestProperty);
        
        try (InputStream inputStream = connection.getInputStream();
             OutputStream outputStream = Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            
            Hasher hasher = hashFunction.newHasher();
            byte[] buffer = new byte[8196];
            long totalBytes = 0L;
            
            int bytesRead;
            while ((bytesRead = inputStream.read(buffer)) >= 0) {
                totalBytes += bytesRead;
                downloadProgressListener.downloadedBytes(totalBytes);
                
                if (totalBytes > maxSize) {
                    throw new IOException("Filesize was bigger than maximum allowed (got >= " + totalBytes + ", limit was " + maxSize + ")");
                }
                
                if (Thread.interrupted()) {
                    LOGGER.error("INTERRUPTED");
                    throw new IOException("Download interrupted");
                }
                
                outputStream.write(buffer, 0, bytesRead);
                hasher.putBytes(buffer, 0, bytesRead);
            }
            
            return hasher.hash();
        } finally {
            connection.disconnect();
        }
    }

    private record ChunkResult(long start, byte[] data) {
    }
}