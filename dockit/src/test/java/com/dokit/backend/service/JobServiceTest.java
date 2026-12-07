package com.dokit.backend.service;

import com.dokit.backend.entity.Document;
import com.dokit.backend.entity.ProcessingJob;
import com.dokit.backend.processor.DocumentProcessor;
import com.dokit.backend.repository.DocumentRepository;
import com.dokit.backend.repository.ProcessingJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JobServiceTest {

    @Mock
    private ProcessingJobRepository jobRepository;

    @Mock
    private DocumentRepository documentRepository;

    @Mock
    private DocumentProcessor documentProcessor;

    @InjectMocks
    private JobService jobService;

    private UUID ownerId;
    private UUID attackerId;
    private UUID docId;
    private UUID jobId;
    private ProcessingJob failedJob;

    @BeforeEach
    void setUp() {
        ownerId = UUID.randomUUID();
        attackerId = UUID.randomUUID();
        docId = UUID.randomUUID();
        jobId = UUID.randomUUID();

        failedJob = new ProcessingJob(docId);
        ReflectionTestUtils.setField(failedJob, "id", jobId);
        ReflectionTestUtils.setField(failedJob, "ownerId", ownerId);
        ReflectionTestUtils.setField(failedJob, "status", "FAILED");
        ReflectionTestUtils.setField(failedJob, "attemptCount", 1);
        ReflectionTestUtils.setField(failedJob, "maxAttempts", 3);
    }

    @Test
    void retryJob_blocksIdorAttack_whenUserDoesNotOwnJob() {
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(failedJob));

        SecurityException ex = assertThrows(SecurityException.class,
                () -> jobService.retryJob(jobId, attackerId));

        assertTrue(ex.getMessage().contains("Access denied"));
        verify(documentProcessor, never()).processDocument(any(), any(), any());
    }

    @Test
    void retryJob_blocksRetry_whenMaxAttemptsReached() {
        ReflectionTestUtils.setField(failedJob, "attemptCount", 3);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(failedJob));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> jobService.retryJob(jobId, ownerId));

        assertTrue(ex.getMessage().contains("Maximum retry attempts"));
        verify(documentProcessor, never()).processDocument(any(), any(), any());
    }

    @Test
    void retryJob_blocksRetry_whenJobIsNotFailed() {
        ReflectionTestUtils.setField(failedJob, "status", "COMPLETED");
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(failedJob));

        assertThrows(IllegalStateException.class,
                () -> jobService.retryJob(jobId, ownerId));
    }

    @Test
    void retryJob_requeuesJobAndTriggersProcessor_whenValid() {
        Document doc = new Document();
        ReflectionTestUtils.setField(doc, "id", docId);
        doc.setOriginalFilename("invoice.pdf");
        doc.setStatus("FAILED");

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(failedJob));
        when(documentRepository.findById(docId)).thenReturn(Optional.of(doc));

        ProcessingJob result = jobService.retryJob(jobId, ownerId);

        assertEquals("QUEUED", result.getStatus());
        assertEquals("QUEUED", doc.getStatus());
        verify(jobRepository, times(1)).save(failedJob);
        verify(documentRepository, times(1)).save(doc);
        verify(documentProcessor, times(1))
                .processDocument(eq(docId), eq(jobId), eq("uploads/" + docId + "_invoice.pdf"));
    }
}