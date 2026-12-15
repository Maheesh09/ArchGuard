package com.archguard;

import com.archguard.models.AnalysisJob;
import com.archguard.models.FailureCode;
import com.archguard.models.Violation;
import com.archguard.repositories.AnalysisJobRepository;
import com.archguard.repositories.ViolationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

@Component
public class JobWorker {

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

    /** Directories that never contain the project's own source code. */
    static final Set<String> IGNORED_DIRECTORIES = Set.of(
            ".git",
            ".hg",
            ".svn",
            ".venv",
            "venv",
            "env",
            ".tox",
            ".nox",
            "node_modules",
            "site-packages",
            "__pycache__",
            ".mypy_cache",
            ".pytest_cache");

    private final AnalysisJobRepository jobRepository;
    private final ViolationRepository violationRepository;
    private final SidecarExecutor executor;
    private final RuleEngine engine;
    private final GitService gitService;
    private final GitHubRepositorySizeProbe sizeProbe;
    private final AnalysisLimits limits;
    private final Clock clock;

    public JobWorker(
            AnalysisJobRepository jobRepository,
            ViolationRepository violationRepository,
            SidecarExecutor executor,
            RuleEngine engine,
            GitService gitService,
            GitHubRepositorySizeProbe sizeProbe,
            AnalysisLimits limits,
            Clock clock) {
        this.jobRepository = jobRepository;
        this.violationRepository = violationRepository;
        this.executor = executor;
        this.engine = engine;
        this.gitService = gitService;
        this.sizeProbe = sizeProbe;
        this.limits = limits;
        this.clock = clock;
    }

    /**
     * Returning normally acks the message. Bad messages are logged and dropped instead of
     * throwing, because an exception would requeue them and redeliver them forever.
     */
    @RabbitListener(queues = RabbitMQConfig.QUEUE_NAME)
    public void processJob(String jobIdStr) {
        UUID jobId;
        try {
            jobId = UUID.fromString(jobIdStr == null ? "" : jobIdStr.strip());
        } catch (IllegalArgumentException e) {
            log.warn("[WORKER] Discarding message with invalid job ID: '{}'", jobIdStr);
            return;
        }
        log.info("[WORKER] Picked up job ID: {}", jobId);

        // Fetch job from database
        Optional<AnalysisJob> found = jobRepository.findById(jobId);
        if (found.isEmpty()) {
            log.warn("[WORKER] Discarding message: job {} not found in database.", jobId);
            return;
        }
        AnalysisJob job = found.get();

        // Update status to IN_PROGRESS
        job.markInProgress();
        jobRepository.save(job);

        // A redelivered or retried job starts from a clean slate instead of duplicating violations
        int removed = violationRepository.deleteByJobId(jobId);
        if (removed > 0) {
            log.info("[WORKER] Removed {} violations from a previous run of job {}.", removed, jobId);
        }

        // The whole job, clone included, must finish within max-job-duration
        Instant deadline = clock.instant().plus(limits.maxJobDuration());

        Path repoDir = null;
        try {
            checkReportedRepositorySize(job.getRepositoryUrl());

            repoDir = gitService.workspaceFor(jobId.toString());
            gitService.cloneRepository(job.getRepositoryUrl(), repoDir);

            AnalysisSummary summary = analyse(jobId, repoDir, deadline);

            job.markCompleted(summary.filesAnalyzed(), summary.filesSkipped());
            jobRepository.save(job);
            log.info("[WORKER] Job ID: {} completed successfully.", jobId);

        } catch (JobFailedException e) {
            fail(job, e.getFailureCode(), e.getMessage());
        } catch (RepositoryUrlValidator.InvalidRepositoryUrlException e) {
            fail(job, FailureCode.REPOSITORY_NOT_FOUND, e.getMessage());
        } catch (SidecarExecutor.SidecarUnavailableException e) {
            fail(job, FailureCode.SIDECAR_UNAVAILABLE, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(job, FailureCode.INTERNAL_ERROR, "The worker was interrupted while processing the job.");
        } catch (Exception e) {
            // Unexpected: keep the stack trace in the log, but never show raw details to clients
            log.error("[WORKER] Job {} failed unexpectedly", jobId, e);
            fail(job, FailureCode.INTERNAL_ERROR, "Internal error while processing the job.");
        } finally {
            // Always remove the clone, whether the job succeeded or not
            gitService.deleteQuietly(repoDir);
        }
    }

    private void fail(AnalysisJob job, FailureCode code, String message) {
        log.error("[WORKER] Job {} failed with {}: {}", job.getId(), code, message);
        job.markFailed(code, message);
        jobRepository.save(job);
    }

    /** Fails fast, before cloning, when GitHub already reports the repository as too large. */
    private void checkReportedRepositorySize(String repositoryUrl) throws JobFailedException {
        OptionalLong sizeKb = sizeProbe.sizeKilobytes(repositoryUrl);
        if (sizeKb.isPresent() && sizeKb.getAsLong() * 1024 > limits.maxRepositoryBytes()) {
            throw new JobFailedException(
                    FailureCode.LIMIT_EXCEEDED,
                    "Repository is " + sizeKb.getAsLong() / 1024 + " MB according to GitHub; the limit is "
                            + limits.maxRepositoryMegabytes() + " MB.");
        }
    }

    record AnalysisSummary(int filesAnalyzed, int filesSkipped) {}

    private AnalysisSummary analyse(UUID jobId, Path repoDir, Instant deadline)
            throws IOException, InterruptedException, JobFailedException {
        DiscoveredFiles discovered = findPythonFiles(repoDir, limits);
        List<Path> pythonFiles = discovered.pythonFiles();
        log.info(
                "[WORKER] Found {} Python files to analyze ({} skipped as too large).",
                pythonFiles.size(),
                discovered.oversizedFiles());

        // Symlinks are already excluded; this also guards against anything that resolves outside the clone
        Path realRepoDir = repoDir.toRealPath();

        int skipped = discovered.oversizedFiles();
        int analysed = 0;
        for (Path pyFile : pythonFiles) {
            if (!clock.instant().isBefore(deadline)) {
                throw new JobFailedException(
                        FailureCode.LIMIT_EXCEEDED,
                        "Analysis took longer than the limit of "
                                + limits.maxJobDuration().toMinutes() + " minutes.");
            }

            // Rules match on the path inside the repo, never on the temp clone location
            String relativePath = relativize(repoDir, pyFile);

            if (!pyFile.toRealPath().startsWith(realRepoDir)) {
                skipped++;
                log.warn("[WORKER] Skipping {}: it resolves outside the repository.", relativePath);
                continue;
            }

            // One unparseable file is skipped; it must not fail the whole job.
            // SidecarUnavailableException (no Python, no script) is not caught here and fails the job.
            PythonFileFacts facts;
            try {
                facts = executor.parsePythonFile(pyFile.toAbsolutePath());
            } catch (SidecarExecutor.SidecarException e) {
                skipped++;
                log.warn("[WORKER] Skipping {}: {}", relativePath, e.getMessage());
                continue;
            }
            if (facts.hasError()) {
                skipped++;
                log.warn("[WORKER] Skipping {}: {}", relativePath, facts.error());
                continue;
            }
            analysed++;

            for (RuleEngine.ViolationResult v : engine.evaluateViewBoundary(relativePath, facts.imports())) {
                violationRepository.save(new Violation(jobId, v.filePath(), v.ruleBroken(), v.lineNumber()));
                log.info(
                        "[WORKER Saved Violation] File: {} | Line: {} | Rule: {}",
                        v.filePath(),
                        v.lineNumber(),
                        v.ruleBroken());
            }
        }

        if (skipped > 0) {
            log.warn("[WORKER] {} of {} Python files were skipped.", skipped, analysed + skipped);
        }
        return new AnalysisSummary(analysed, skipped);
    }

    /** Python files to analyse, plus how many were left out because they are too large. */
    record DiscoveredFiles(List<Path> pythonFiles, int oversizedFiles) {}

    /**
     * All .py files under the repo, skipping VCS metadata, virtualenvs and caches. Symbolic links
     * are never returned: walkFileTree does not follow them and a link is not a regular file.
     *
     * @throws JobFailedException with LIMIT_EXCEEDED when the repository is too big on disk or has
     *     too many Python files
     */
    static DiscoveredFiles findPythonFiles(Path repoDir, AnalysisLimits limits) throws IOException, JobFailedException {
        List<Path> files = new ArrayList<>();
        int[] oversized = {0};
        long[] totalBytes = {0};
        String[] limitExceeded = {null};
        Files.walkFileTree(repoDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(repoDir)
                        && IGNORED_DIRECTORIES.contains(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE; // symbolic links, devices, ...
                }
                totalBytes[0] += attrs.size();
                if (totalBytes[0] > limits.maxRepositoryBytes()) {
                    limitExceeded[0] = "Repository is larger than the limit of " + limits.maxRepositoryMegabytes()
                            + " MB on disk.";
                    return FileVisitResult.TERMINATE;
                }
                if (!file.getFileName().toString().endsWith(".py")) {
                    return FileVisitResult.CONTINUE;
                }
                if (attrs.size() > limits.maxFileBytes()) {
                    oversized[0]++;
                    log.warn(
                            "[WORKER] Skipping {}: {} KB is larger than the limit of {} KB.",
                            relativize(repoDir, file),
                            attrs.size() / 1024,
                            limits.maxFileKilobytes());
                    return FileVisitResult.CONTINUE;
                }
                files.add(file);
                if (files.size() > limits.maxPythonFiles()) {
                    limitExceeded[0] = "Repository has more than " + limits.maxPythonFiles() + " Python files.";
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        // A FileVisitor may only throw IOException, so the limit is reported after the walk stops
        if (limitExceeded[0] != null) {
            throw new JobFailedException(FailureCode.LIMIT_EXCEEDED, limitExceeded[0]);
        }
        files.sort(null);
        return new DiscoveredFiles(files, oversized[0]);
    }

    /** Repo-relative path with '/' separators, e.g. "app/views/profile.py". */
    static String relativize(Path repoRoot, Path file) {
        return repoRoot.toAbsolutePath()
                .normalize()
                .relativize(file.toAbsolutePath().normalize())
                .toString()
                .replace(File.separatorChar, '/');
    }
}
