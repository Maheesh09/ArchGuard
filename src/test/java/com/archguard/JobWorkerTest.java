package com.archguard;

import com.archguard.models.AnalysisJob;
import com.archguard.models.FailureCode;
import com.archguard.models.JobStatus;
import com.archguard.models.Violation;
import com.archguard.repositories.AnalysisJobRepository;
import com.archguard.repositories.ViolationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobWorkerTest {

    @TempDir
    Path tmp;

    private final AnalysisJobRepository jobRepository = mock(AnalysisJobRepository.class);
    private final ViolationRepository violationRepository = mock(ViolationRepository.class);
    private final SidecarExecutor executor = mock(SidecarExecutor.class);
    private final GitService gitService = mock(GitService.class);
    private final GitHubRepositorySizeProbe sizeProbe = mock(GitHubRepositorySizeProbe.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private final JobWorker worker = workerWith(AnalysisLimits.DEFAULTS);

    private JobWorker workerWith(AnalysisLimits limits) {
        return new JobWorker(
                jobRepository, violationRepository, executor, new RuleEngine(), gitService, sizeProbe, limits, clock);
    }

    private final UUID jobId = UUID.randomUUID();
    private final AnalysisJob job = new AnalysisJob("https://github.com/owner/repo.git");
    private Path repoDir;

    @BeforeEach
    void setUp() throws Exception {
        repoDir = tmp.resolve(jobId.toString());
        Files.createDirectories(repoDir);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(gitService.workspaceFor(jobId.toString())).thenReturn(repoDir);
    }

    private Path writeFile(String relative) throws IOException {
        Path file = repoDir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "");
        return file;
    }

    private static PythonFileFacts facts(ImportStatement... imports) {
        return new PythonFileFacts("f.py", List.of(imports), null);
    }

    @Test
    void savesViolationsWithRepoRelativePathsAndCleansUp() throws Exception {
        Path view = writeFile("app/views/profile.py");
        Path service = writeFile("app/services/user.py");
        when(executor.parsePythonFile(view.toAbsolutePath()))
                .thenReturn(facts(new ImportStatement("sqlalchemy", List.of(), 0, 2)));
        when(executor.parsePythonFile(service.toAbsolutePath()))
                .thenReturn(facts(new ImportStatement("sqlalchemy", List.of(), 0, 1)));

        worker.processJob(jobId.toString());

        ArgumentCaptor<Violation> saved = ArgumentCaptor.forClass(Violation.class);
        verify(violationRepository).save(saved.capture());
        assertThat(saved.getValue().getFilePath()).isEqualTo("app/views/profile.py");
        assertThat(saved.getValue().getLineNumber()).isEqualTo(2);
        assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
        verify(gitService).deleteQuietly(repoDir);
    }

    @Test
    void skipsFilesThatFailToParseAndStillCompletes() throws Exception {
        Path broken = writeFile("views/broken.py");
        Path hung = writeFile("views/hung.py");
        Path good = writeFile("views/good.py");
        when(executor.parsePythonFile(broken.toAbsolutePath()))
                .thenReturn(new PythonFileFacts("broken.py", List.of(), "SyntaxError: invalid syntax (line 1)"));
        when(executor.parsePythonFile(hung.toAbsolutePath()))
                .thenThrow(new SidecarExecutor.SidecarException("timed out"));
        when(executor.parsePythonFile(good.toAbsolutePath()))
                .thenReturn(facts(new ImportStatement("sqlite3", List.of(), 0, 1)));

        worker.processJob(jobId.toString());

        verify(violationRepository).save(any(Violation.class));
        assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
        assertThat(job.getFilesAnalyzed()).isEqualTo(1);
        assertThat(job.getFilesSkipped()).isEqualTo(2);
    }

    @Test
    void failsTheJobWhenTheSidecarCannotRunAtAll() throws Exception {
        writeFile("views/a.py");
        when(executor.parsePythonFile(any()))
                .thenThrow(new SidecarExecutor.SidecarUnavailableException("no python", null));

        worker.processJob(jobId.toString());

        assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(job.getFailureCode()).isEqualTo(FailureCode.SIDECAR_UNAVAILABLE);
        verify(gitService).deleteQuietly(repoDir);
    }

    @Test
    void cleansUpTheCloneWhenCloningFails() throws Exception {
        doThrow(new RuntimeException("network down")).when(gitService).cloneRepository(any(), eq(repoDir));

        worker.processJob(jobId.toString());

        assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(job.getFailureCode()).isEqualTo(FailureCode.INTERNAL_ERROR);
        assertThat(job.getErrorMessage()).isEqualTo("Internal error while processing the job.");
        verify(gitService).deleteQuietly(repoDir);
        verify(violationRepository, never()).save(any());
    }

    @Test
    void deletesViolationsFromAPreviousRunBeforeAnalysing() throws Exception {
        worker.processJob(jobId.toString());

        verify(violationRepository).deleteByJobId(jobId);
    }

    @Test
    void unknownJobIdIsAckedWithoutThrowing() throws Exception {
        UUID unknown = UUID.randomUUID();
        when(jobRepository.findById(unknown)).thenReturn(Optional.empty());

        worker.processJob(unknown.toString()); // must not throw, or RabbitMQ would redeliver it

        verify(gitService, never()).cloneRepository(any(), any());
        verify(jobRepository, never()).save(any());
    }

    @Test
    void malformedMessageIsAckedWithoutThrowing() throws Exception {
        worker.processJob("not-a-uuid");
        worker.processJob(null);

        verify(jobRepository, never()).findById(any());
        verify(gitService, never()).cloneRepository(any(), any());
    }

    @Test
    void findPythonFilesSkipsVirtualenvsGitAndCaches() throws Exception {
        writeFile("app/main.py");
        writeFile("setup.py");
        writeFile("app/readme.md");
        writeFile(".venv/lib/site.py");
        writeFile("venv/lib/x.py");
        writeFile(".git/hooks/hook.py");
        writeFile("node_modules/pkg/y.py");
        writeFile("app/__pycache__/main.py");

        List<String> found = JobWorker.findPythonFiles(repoDir, AnalysisLimits.DEFAULTS).pythonFiles().stream()
                .map(p -> JobWorker.relativize(repoDir, p))
                .toList();

        assertThat(found).containsExactly("app/main.py", "setup.py");
    }

    @Test
    void keepsTheFailureCodeAndMessageFromTheCloneStep() throws Exception {
        doThrow(new JobFailedException(
                        FailureCode.REPOSITORY_NOT_FOUND, "Repository x does not exist or is not public."))
                .when(gitService)
                .cloneRepository(any(), eq(repoDir));

        worker.processJob(jobId.toString());

        assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(job.getFailureCode()).isEqualTo(FailureCode.REPOSITORY_NOT_FOUND);
        assertThat(job.getErrorMessage()).isEqualTo("Repository x does not exist or is not public.");
        verify(gitService).deleteQuietly(repoDir);
    }

    @Test
    void rejectedRepositoryUrlFailsWithRepositoryNotFound() throws Exception {
        doThrow(new RepositoryUrlValidator.InvalidRepositoryUrlException("Only GitHub URLs are supported."))
                .when(gitService)
                .cloneRepository(any(), eq(repoDir));

        worker.processJob(jobId.toString());

        assertThat(job.getFailureCode()).isEqualTo(FailureCode.REPOSITORY_NOT_FOUND);
    }

    @Test
    void aRetriedJobClearsTheOldFailureCode() throws Exception {
        job.markFailed(FailureCode.CLONE_FAILED, "earlier attempt");

        worker.processJob(jobId.toString());

        assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
        assertThat(job.getFailureCode()).isNull();
        assertThat(job.getErrorMessage()).isNull();
    }

    private List<String> found(AnalysisLimits limits) throws Exception {
        return JobWorker.findPythonFiles(repoDir, limits).pythonFiles().stream()
                .map(p -> JobWorker.relativize(repoDir, p))
                .toList();
    }

    @Test
    void findPythonFilesSkipsOversizedFilesAndCountsThem() throws Exception {
        writeFile("small.py");
        Files.write(repoDir.resolve("big.py"), new byte[2048]); // 2 KB
        AnalysisLimits oneKbFiles = new AnalysisLimits(500, 5000, 1, Duration.ofMinutes(15));

        JobWorker.DiscoveredFiles discovered = JobWorker.findPythonFiles(repoDir, oneKbFiles);

        assertThat(found(oneKbFiles)).containsExactly("small.py");
        assertThat(discovered.oversizedFiles()).isEqualTo(1);
    }

    @Test
    void findPythonFilesFailsWhenThereAreTooManyPythonFiles() throws Exception {
        writeFile("a.py");
        writeFile("b.py");
        writeFile("c.py");
        AnalysisLimits twoFiles = new AnalysisLimits(500, 2, 1024, Duration.ofMinutes(15));

        assertThatThrownBy(() -> JobWorker.findPythonFiles(repoDir, twoFiles))
                .isInstanceOf(JobFailedException.class)
                .extracting(e -> ((JobFailedException) e).getFailureCode())
                .isEqualTo(FailureCode.LIMIT_EXCEEDED);
    }

    @Test
    void findPythonFilesFailsWhenTheRepositoryIsTooBigOnDisk() throws Exception {
        Files.write(repoDir.resolve("data.bin"), new byte[2 * 1024 * 1024]); // 2 MB, not even Python
        AnalysisLimits oneMbRepo = new AnalysisLimits(1, 5000, 1024, Duration.ofMinutes(15));

        assertThatThrownBy(() -> JobWorker.findPythonFiles(repoDir, oneMbRepo))
                .isInstanceOf(JobFailedException.class)
                .hasMessageContaining("1 MB");
    }

    @Test
    void findPythonFilesNeverReturnsSymbolicLinks() throws Exception {
        Path real = writeFile("real.py");
        Path outside = Files.writeString(tmp.resolve("outside.py"), "");
        try {
            Files.createSymbolicLink(repoDir.resolve("link_to_real.py"), real);
            Files.createSymbolicLink(repoDir.resolve("link_outside.py"), outside);
            Files.createSymbolicLink(repoDir.resolve("linked_dir"), tmp);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            assumeTrue(false, "This JVM cannot create symbolic links (e.g. Windows without developer mode)");
        }

        assertThat(found(AnalysisLimits.DEFAULTS)).containsExactly("real.py");
    }

    @Test
    void failsBeforeCloningWhenGitHubReportsTheRepositoryAsTooLarge() throws Exception {
        when(sizeProbe.sizeKilobytes(any())).thenReturn(OptionalLong.of(600 * 1024)); // 600 MB

        worker.processJob(jobId.toString());

        assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(job.getFailureCode()).isEqualTo(FailureCode.LIMIT_EXCEEDED);
        verify(gitService, never()).cloneRepository(any(), any());
    }

    @Test
    void failsWhenTheJobRunsPastItsDeadline() throws Exception {
        writeFile("app/main.py");
        AnalysisLimits noTime = new AnalysisLimits(500, 5000, 1024, Duration.ZERO);

        workerWith(noTime).processJob(jobId.toString());

        assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(job.getFailureCode()).isEqualTo(FailureCode.LIMIT_EXCEEDED);
        verify(executor, never()).parsePythonFile(any());
        verify(gitService).deleteQuietly(repoDir);
    }

    @Test
    void oversizedFilesAreCountedAsSkippedAndTheJobCompletes() throws Exception {
        Path small = writeFile("views/small.py");
        Files.write(repoDir.resolve("views/big.py"), new byte[2048]);
        when(executor.parsePythonFile(small.toAbsolutePath())).thenReturn(facts());

        workerWith(new AnalysisLimits(500, 5000, 1, Duration.ofMinutes(15))).processJob(jobId.toString());

        assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
        assertThat(job.getFilesAnalyzed()).isEqualTo(1);
        assertThat(job.getFilesSkipped()).isEqualTo(1);
    }
}
