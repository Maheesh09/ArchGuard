package com.archguard;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Upper bounds for one analysis job, so a single submission cannot fill the disk or keep a
 * worker busy for hours. Bound from {@code archguard.limits.*} in application.properties.
 *
 * @param maxRepositoryMegabytes largest repository (GitHub reported size and size on disk)
 * @param maxPythonFiles most Python files one job may analyse; more fails the job
 * @param maxFileKilobytes larger single files are skipped and counted in filesSkipped
 * @param maxJobDuration wall clock budget for one job, checked between files
 */
@ConfigurationProperties("archguard.limits")
public record AnalysisLimits(
        @DefaultValue("500") long maxRepositoryMegabytes,
        @DefaultValue("5000") int maxPythonFiles,
        @DefaultValue("1024") long maxFileKilobytes,
        @DefaultValue("15m") Duration maxJobDuration) {

    /** The same values as the defaults above, for tests and code outside Spring. */
    public static final AnalysisLimits DEFAULTS = new AnalysisLimits(500, 5000, 1024, Duration.ofMinutes(15));

    public long maxRepositoryBytes() {
        return maxRepositoryMegabytes * 1024 * 1024;
    }

    public long maxFileBytes() {
        return maxFileKilobytes * 1024;
    }
}
