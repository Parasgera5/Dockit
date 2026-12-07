package com.dokit.backend.service;

import com.dokit.backend.entity.Document;
import com.dokit.backend.processor.DocumentProcessor;
import com.dokit.backend.repository.DocumentRepository;
import com.dokit.backend.repository.ProcessingJobRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DocumentServiceTest {

    @Mock
    private DocumentRepository documentRepository;

    @Mock
    private ProcessingJobRepository jobRepository;

    @Mock
    private DocumentProcessor documentProcessor;

    @InjectMocks
    private DocumentService documentService;

    @Test
    void uploadDocument_rejectsEmptyFile() {
        MockMultipartFile emptyFile = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);

        assertThrows(IllegalArgumentException.class,
                () -> documentService.uploadDocument(emptyFile, UUID.randomUUID()));

        verify(documentRepository, never()).save(any());
    }

    @Test
    void getUserDocuments_queriesOnlyByOwnerId() {
        UUID ownerId = UUID.randomUUID();
        Document doc = new Document();
        doc.setOriginalFilename("report.pdf");
        when(documentRepository.findByOwnerIdOrderByCreatedAtDesc(ownerId)).thenReturn(List.of(doc));

        List<Document> results = documentService.getUserDocuments(ownerId);

        assertEquals(1, results.size());
        assertEquals("report.pdf", results.get(0).getOriginalFilename());
        verify(documentRepository, times(1)).findByOwnerIdOrderByCreatedAtDesc(ownerId);
    }
}