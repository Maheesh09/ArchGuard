package com.archguard;

import com.archguard.models.FailureCode;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.InvalidRemoteException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.util.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

@Service
public class GitService {

    private static final Logger log = LoggerFactory.getLogger(GitService.class);

    private final Path workspaceRoot;
    private final int timeoutSeconds;

    public GitService(
            @Value("${archguard.git.workspace:${java.io.tmpdir}/archguard/jobs}") String workspaceRoot,
            @Value("${archguard.git.timeout-seconds:120}") int timeoutSeconds) {
        this.workspaceRoot = Path.of(workspaceRoot).toAbsolutePath().normalize();
        this.timeoutSeconds = timeoutSeconds;
    }

    /** The directory a job's repository is cloned into. */
    public Path workspaceFor(String jobId) {
        Path dir = workspaceRoot.resolve(jobId).normalize();
        if (!dir.startsWith(workspaceRoot) || dir.equals(workspaceRoot)) {
            throw new IllegalArgumentException("Invalid job id for workspace: " + jobId);
        }
        return dir;
    }

    /**
     * Shallow-clones a GitHub repository (latest commit only, no tags, no submodules).
     * The caller owns {@code targetDir} and must delete it with {@link #deleteQuietly(Path)}.
     */
    public void cloneRepository(String repoUrl, Path targetDir) throws JobFailedException, IOException {
        String cloneUrl = RepositoryUrlValidator.validate(repoUrl);

        // Start from an empty directory, e.g. when a job is retried
        deleteQuietly(targetDir);
        Files.createDirectories(targetDir);
        log.info("[GIT] Cloning {} into {}", cloneUrl, targetDir);

        try {
            Git.cloneRepository()
                    .setURI(cloneUrl)
                    .setDirectory(targetDir.toFile())
                    .setDepth(1)
                    .setNoTags()
                    .setCloneSubmodules(false)
                    .setTimeout(timeoutSeconds)
                    .call()
                    .close();
        } catch (GitAPIException e) {
            // Full detail goes to the log only; the job gets a safe message without local paths
            log.warn("[GIT] Clone of {} failed: {}", cloneUrl, e.getMessage());
            throw translateCloneFailure(e, cloneUrl);
        }
    }

    static JobFailedException translateCloneFailure(GitAPIException e, String cloneUrl) {
        if (isTimeout(e)) {
            return new JobFailedException(FailureCode.CLONE_TIMEOUT, "Cloning " + cloneUrl + " timed out.", e);
        }
        String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
        // GitHub answers "authentication required" for repositories that do not exist or are private
        if (e instanceof InvalidRemoteException
                || (e instanceof TransportException
                        && (message.contains("authentication")
                                || message.contains("not authorized")
                                || message.contains("not found")))) {
            return new JobFailedException(
                    FailureCode.REPOSITORY_NOT_FOUND,
                    "Repository " + cloneUrl + " does not exist or is not public.",
                    e);
        }
        return new JobFailedException(FailureCode.CLONE_FAILED, "Could not clone " + cloneUrl + ".", e);
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof InterruptedIOException) { // includes SocketTimeoutException
                return true;
            }
            String message = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
            if (message.contains("timed out") || message.contains("timeout")) {
                return true;
            }
        }
        return false;
    }

    /** Recursively deletes a directory, including read-only git pack files. Never throws. */
    public void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try {
            FileUtils.delete(dir.toFile(), FileUtils.RECURSIVE | FileUtils.RETRY | FileUtils.SKIP_MISSING);
        } catch (IOException e) {
            log.warn("[GIT] Could not delete {}: {}", dir, e.getMessage());
        }
    }
}
