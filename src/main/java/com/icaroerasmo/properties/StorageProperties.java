package com.icaroerasmo.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "storage")
public class StorageProperties implements ConfigYaml {

    /**
     * Default for {@link #minSegmentSize}: segments below this size are useless
     * leftovers of a camera failure (a few KB instead of tens of MB) and are
     * discarded instead of being moved to records or listed by the API.
     */
    public static final String DEFAULT_MIN_SEGMENT_SIZE = "1MB";

    private String fileMoverInterval = "5m";
    private String deleteOldFilesCron = "0 30 0 * * *";
    private String tmpFolder = "/app/data/tmp";
    private String recordsFolder = "/app/data/records";
    private String thumbnailFolder = "/app/data/thumbs";
    private String maxRecordsFolderSize = "10G";
    private String maxAgeRemoteVideoFiles = "20d";
    private String minSegmentSize = DEFAULT_MIN_SEGMENT_SIZE;
}