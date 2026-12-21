package com.icaroerasmo.util;

import com.icaroerasmo.properties.StorageProperties;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Log4j2
@Component
@RequiredArgsConstructor
public class FfmpegUtil {

    public static final String INDEX = ".index";

    @Getter
    private final ReentrantLock indexFileLock = new ReentrantLock();

    private final StorageProperties storageProperties;
    private final PropertiesUtil propertiesUtil;

    public Map<String, String> extractInfoFromFileName(String input) {

        Map<String, String> dateMap = new HashMap<>();

        String regex = "(.+)(\\d{4})-(\\d{2})-(\\d{2})_(\\d{2})-(\\d{2})-(\\d{2})\\.mkv";
        Pattern pattern = Pattern.compile(regex);
        Matcher matcher = pattern.matcher(input);

        if(!matcher.matches()) {
            throw new IllegalArgumentException("Input string does not match the expected pattern.");
        }

        final String camName = matcher.group(1);
        final int year = Integer.parseInt(matcher.group(2));
        final int month = Integer.parseInt(matcher.group(3));
        final int day = Integer.parseInt(matcher.group(4));
        final int hour = Integer.parseInt(matcher.group(5));
        final int minute = Integer.parseInt(matcher.group(6));
        final int second = Integer.parseInt(matcher.group(7));

        dateMap.put("camName", camName);
        dateMap.put("year", String.valueOf(year));
        dateMap.put("month", String.valueOf(month));
        dateMap.put("day", String.valueOf(day));
        dateMap.put("hour", String.valueOf(hour));
        dateMap.put("minute", String.valueOf(minute));
        dateMap.put("second", String.valueOf(second));

        return dateMap;
    }

    public void deleteEmptyFolders(Path files) {
        log.info("Deleting empty folders");
        deleteEmptyFoldersRecursively(Stream.of(files));
        log.info("Done deleting empty folders");
    }

    private void deleteEmptyFoldersRecursively(Stream<Path> folders) {

        try {
            folders.filter(Files::isDirectory).forEach(directory -> {
                try(Stream<Path> files = Files.list(directory)) {
                    if(files.findAny().isEmpty()) {
                        log.info("Deleting folder: {}", directory);
                        Files.delete(directory);
                    } else {
                        deleteEmptyFoldersRecursively(Files.list(directory));
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        } catch (Exception e) {
            log.error("Error deleting folder: {}", e.getMessage());
        }
    }

    private long deleteOldestFiles(Path recordsFolder, long maxFolderSizeInBytes, long currentTotalSize) {

        indexFileLock.lock();

        try {
            List<Path> filesByLastModified;

            try(Stream<Path> fileStream = Files.walk(recordsFolder)) {
                filesByLastModified = fileStream.
                        filter(Files::isRegularFile).
                        filter(file -> !file.getFileName().toString().startsWith(".")).
                        sorted(Comparator.comparingLong(this::lastModifiedMillis)).
                        collect(Collectors.toList());
            } catch (IOException e) {
                log.error("Error listing records folder to delete oldest files: {}", e.getMessage());
                return currentTotalSize;
            }

            long totalSize = currentTotalSize;

            try {
                for(Path file : filesByLastModified) {
                    if(totalSize <= maxFolderSizeInBytes) {
                        break;
                    }
                    long size = propertiesUtil.sizeOfFile(file);
                    if(Files.deleteIfExists(file)) {
                        totalSize -= size;
                        log.info("Deleted oldest file to comply with max records folder size: {}", file);
                    }
                }
            } catch (IOException e) {
                log.error("Error deleting oldest file: {}", e.getMessage());
            }

            return totalSize;

        } catch (RuntimeException e) {
            log.error("Unexpected error deleting oldest files: {}", e.getMessage(), e);
            return currentTotalSize;
        } finally {
            indexFileLock.unlock();
        }
    }

    private long lastModifiedMillis(Path path) {
        try {
            return path.toFile().lastModified();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    public void moveFilesToRecordsFolder(List<String> fileNames) {

        log.info("Moving files to records folder");

        final Path tmpFolder = Paths.get(storageProperties.getTmpFolder());
        final Path recordsFolder = Paths.get(storageProperties.getRecordsFolder());
        final Path indexFile = recordsFolder.resolve(INDEX);

        final long maxFolderSizeInBytes =
                propertiesUtil.storageUnitConverter(
                        storageProperties.getMaxRecordsFolderSize(), "B");

        // Segments below this size are leftovers of a camera failure: they hold no
        // usable video and must never reach records (nor the Drive sync).
        final long minSegmentSizeInBytes =
                propertiesUtil.storageUnitConverterOrDefault(
                        storageProperties.getMinSegmentSize(), "B",
                        StorageProperties.DEFAULT_MIN_SEGMENT_SIZE);

        final AtomicLong discardedSegments = new AtomicLong();

        // The whole records tree used to be walked once PER FILE. Keep a running
        // total for the batch instead and only re-list files when the cap is hit.
        final AtomicLong recordsSize = new AtomicLong(propertiesUtil.sizeOfFile(recordsFolder));

        fileNames.parallelStream().
            map(fileName -> Map.entry(fileName, tmpFolder.resolve(fileName))).
            filter(entry -> Files.exists(entry.getValue())).
            sorted(filesNamesComparator()).
            map(filesPathMapper(recordsFolder)).
            forEachOrdered(filesMover(recordsFolder, indexFile, maxFolderSizeInBytes, recordsSize,
                    minSegmentSizeInBytes, discardedSegments));

        if(discardedSegments.get() > 0) {
            log.info("Discarded {} segment(s) smaller than {} bytes ({})",
                    discardedSegments.get(), minSegmentSizeInBytes,
                    storageProperties.getMinSegmentSize());
        }

        log.info("Done moving files to records folder");
    }

    private Consumer<Map.Entry<Path, Path>> filesMover(
            Path recordsFolder, Path indexFile, long maxFolderSizeInBytes, AtomicLong recordsSize,
            long minSegmentSizeInBytes, AtomicLong discardedSegments) {
        return (entry) -> {

            final Path originPath = entry.getKey();
            final Path destinationPath = entry.getValue();

            log.info("Moving file: {} to {}", entry.getKey(), entry.getValue());

            long sizeOfFile = propertiesUtil.sizeOfFile(originPath);

            if(sizeOfFile < minSegmentSizeInBytes) {
                discardSmallSegment(originPath, sizeOfFile, minSegmentSizeInBytes, discardedSegments);
                return;
            }

            String indexLine;

            try {
                Files.move(originPath, destinationPath);
                BasicFileAttributes attrs = Files.readAttributes(destinationPath, BasicFileAttributes.class);
                indexLine = String.format("%s,%d,%s%n", destinationPath, attrs.size(), attrs.lastModifiedTime());
            } catch (IOException e) {
                log.error("Error moving file: {}", e.getMessage(), e);
                log.debug("Error moving file: {}", e.getMessage());
                return;
            }

            boolean success = true;

            try {
                log.info("Writing to index file: {}", indexLine.substring(0, indexLine.length()-1));

                indexFileLock.lock();

                // Creates copy of original index file
                final Path tmpFile = generateTmpPath(indexFile);

                if(indexFile.toFile().exists()) {
                    Files.copy(indexFile, tmpFile, StandardCopyOption.REPLACE_EXISTING);
                }

                // Write new file name to index file
                Files.write(tmpFile, indexLine.getBytes(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);

                // Replace original index file with new one
                Files.copy(tmpFile, indexFile, StandardCopyOption.REPLACE_EXISTING);

            } catch (Exception e) {
                log.error("Error writing to index file: {}", e.getMessage(), e);
                log.debug("Error writing to index file: {}", e.getMessage());
                success = false;
            } finally {
                indexFileLock.unlock();
            }

            if(success) {
                log.info("File {} moved successfully.", entry.getKey());
                recordsSize.addAndGet(sizeOfFile);
                if(recordsSize.get() > maxFolderSizeInBytes) {
                    recordsSize.set(deleteOldestFiles(
                            recordsFolder, maxFolderSizeInBytes, recordsSize.get()));
                }
            } else {
                log.error("Error when trying to move file: {}.", entry.getKey());
            }
        };
    }

    /**
     * Drops a segment that is too small to be useful (a camera failure produces a few
     * KB of muxed video instead of tens of MB). The file is deleted from tmp so it is
     * never moved to records, never indexed and never synced to the Drive. Callers only
     * hand over segments that are already closed (done-segments list or stale orphans),
     * so the muxer is no longer writing them.
     */
    private void discardSmallSegment(
            Path segment, long sizeOfFile, long minSegmentSizeInBytes, AtomicLong discardedSegments) {
        log.warn("Discarding segment below minimum size: {} ({} bytes < {} bytes)",
                segment.getFileName(), sizeOfFile, minSegmentSizeInBytes);
        try {
            if(Files.deleteIfExists(segment)) {
                discardedSegments.incrementAndGet();
                log.info("Small segment discarded: {}", segment);
            }
        } catch (IOException e) {
            log.error("Error discarding small segment {}: {}", segment, e.getMessage(), e);
            log.debug("Error discarding small segment: {}", e.getMessage());
        }
    }

    private Function<Map.Entry<String, Path>, Map.Entry<Path, Path>> filesPathMapper(Path recordsFolder) {
        return entry -> {
            final String fileName = entry.getKey();
            final Path originPath = entry.getValue();
            final Map<String, String> dateMap = extractInfoFromFileName(fileName);

            final int month = Integer.parseInt(dateMap.get("month"));
            final String monthName = Month.of(month).getDisplayName(TextStyle.FULL, Locale.getDefault());

            final Path destinationFolder =
                    Paths.get(recordsFolder.toString(), dateMap.get("year"),
                            monthName, dateMap.get("day"),
                            dateMap.get("hour"), dateMap.get("camName"));
            final Path destinationPath = destinationFolder.resolve(fileName);

            if (!Files.exists(destinationFolder)) {
                try {
                    Files.createDirectories(destinationFolder);
                } catch (Exception e) {
                    log.error("Error creating folder: {}", e.getMessage());
                    log.debug("Error creating folder: {}", e.getMessage(), e);
                    throw new RuntimeException(e);
                }
            }
            return Map.entry(originPath, destinationPath);
        };
    }

    private Comparator<Map.Entry<String, Path>> filesNamesComparator() {
        return (entry1, entry2) -> {

            final Map<String, String> info1 = extractInfoFromFileName(entry1.getKey());
            final Map<String, String> info2 = extractInfoFromFileName(entry2.getKey());

            // Multiplies by -1 to reverse the order
            BiFunction<Integer, Integer, Integer> intComparator = (Integer x, Integer y) -> -1 * Integer.compare(x, y);

            int year1 = Integer.parseInt(info1.get("year"));
            int year2 = Integer.parseInt(info2.get("year"));

            if (year1 != year2) {
                return intComparator.apply(year1, year2);
            }

            int month1 = Integer.parseInt(info1.get("month"));
            int month2 = Integer.parseInt(info2.get("month"));

            if (month1 != month2) {
                return intComparator.apply(month1, month2);
            }

            int day1 = Integer.parseInt(info1.get("day"));
            int day2 = Integer.parseInt(info2.get("day"));

            if (day1 != day2) {
                return intComparator.apply(day1, day2);
            }

            int hour1 = Integer.parseInt(info1.get("hour"));
            int hour2 = Integer.parseInt(info2.get("hour"));

            if (hour1 != hour2) {
                return intComparator.apply(hour1, hour2);
            }

            int minute1 = Integer.parseInt(info1.get("minute"));
            int minute2 = Integer.parseInt(info2.get("minute"));

            if (minute1 != minute2) {
                return intComparator.apply(minute1, minute2);
            }

            int second1 = Integer.parseInt(info1.get("second"));
            int second2 = Integer.parseInt(info2.get("second"));

            if (second1 != second2) {
                return intComparator.apply(second1, second2);
            }

            return entry1.getKey().compareTo(entry2.getKey());
        };
    }

    private Path generateTmpPath(Path originalFile) {
        return originalFile.getParent().
                resolve(originalFile.getName(
                        originalFile.getNameCount() - 1) + ".tmp");
    }
}