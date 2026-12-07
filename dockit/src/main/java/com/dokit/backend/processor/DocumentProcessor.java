package com.dokit.backend.processor;

import java.io.BufferedWriter;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import org.apache.tika.Tika;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import com.dokit.backend.entity.Document;
import com.dokit.backend.entity.ProcessingJob;
import com.dokit.backend.repository.DocumentRepository;
import com.dokit.backend.repository.ProcessingJobRepository;

@Component
public class DocumentProcessor {

    private static final int BUFFER_SIZE = 8192; // 8 KB fixed RAM buffer per worker thread
    private static final int MAX_DB_PREVIEW_CHARS = 50_000; // ~50 KB max stored in PostgreSQL
    private static final String EXTRACTED_DIR = "uploads/extracted/";

    private final DocumentRepository documentRepository;
    private final ProcessingJobRepository jobRepository;
    private final Tika tika = new Tika();

    public DocumentProcessor(DocumentRepository documentRepository,
                             ProcessingJobRepository jobRepository) {
        this.documentRepository = documentRepository;
        this.jobRepository = jobRepository;
    }

    // Keep your custom executor name here if you configured one (e.g., @Async("taskExecutor"))
    @Async
    public void processDocument(UUID documentId, UUID jobId, String filePath) {
        Document doc = documentRepository.findById(documentId).orElseThrow();
        ProcessingJob job = jobRepository.findById(jobId).orElseThrow();

        Path rawFilePath = Path.of(filePath);
        Path extractedFilePath = null;

        try {
            doc.setStatus("PROCESSING");
            job.setStatus("PROCESSING");
            documentRepository.save(doc);
            jobRepository.save(job);

            Path extractedDirPath = Paths.get(EXTRACTED_DIR).toAbsolutePath();
            Files.createDirectories(extractedDirPath);
            extractedFilePath = extractedDirPath.resolve(documentId + ".txt");

            StringBuilder preview = new StringBuilder();
            long totalCharsExtracted = 0;

            // Stream characters directly from disk -> Tika -> disk using a fixed 8 KB char[] buffer
            try (Reader reader = tika.parse(rawFilePath);
                 BufferedWriter writer = Files.newBufferedWriter(extractedFilePath, StandardCharsets.UTF_8)) {

                char[] buffer = new char[BUFFER_SIZE];
                int charsRead;
                while ((charsRead = reader.read(buffer)) != -1) {
                    writer.write(buffer, 0, charsRead);
                    totalCharsExtracted += charsRead;

                    if (preview.length() < MAX_DB_PREVIEW_CHARS) {
                        int remaining = MAX_DB_PREVIEW_CHARS - preview.length();
                        preview.append(buffer, 0, Math.min(charsRead, remaining));
                    }
                }
            }

            if (totalCharsExtracted > MAX_DB_PREVIEW_CHARS) {
                preview.append("\n\n--- [Preview truncated at 50,000 chars. Full ")
                       .append(totalCharsExtracted)
                       .append(" chars streamed to disk: ")
                       .append(extractedFilePath)
                       .append("] ---");
            }

            doc.setExtractedText(preview.toString());
            doc.setStatus("COMPLETED");
            job.setStatus("COMPLETED");
            job.setErrorMessage(null);

            documentRepository.save(doc);
            jobRepository.save(job);

            deleteQuietly(rawFilePath);

        } catch (Exception e) {
            deleteQuietly(extractedFilePath);

            int attempts = job.getAttemptCount() + 1;
            job.setAttemptCount(attempts);

            String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (errMsg.length() > 500) {
                errMsg = errMsg.substring(0, 500);
            }
            job.setErrorMessage(errMsg);

            if (attempts >= job.getMaxAttempts()) {
                job.setStatus("FATAL_ERROR");
                doc.setStatus("FATAL_ERROR");
                deleteQuietly(rawFilePath);
            } else {
                job.setStatus("FAILED");
                doc.setStatus("FAILED");
            }

            documentRepository.save(doc);
            jobRepository.save(job);
        }
    }

    private void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (Exception ignored) {
            // Do not fail a completed or terminal job if OS delays file deletion
        }
    }
}