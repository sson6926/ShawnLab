package com.infralab.service;

import com.infralab.dto.LabCreatedResponse;
import com.infralab.dto.LabRequests;
import com.infralab.entity.Lab;
import com.infralab.entity.LabVersion;
import jakarta.persistence.EntityManager;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class LabService {
    private final EntityManager entityManager;

    @Transactional
    public LabCreatedResponse create(LabRequests.Create request, UUID authorId) {
        var lab = new Lab(request.slug(), request.title(), request.description(), request.difficulty(),
                request.thumbnailUrl(), authorId);
        var draft = LabVersion.initialDraft(lab);
        entityManager.persist(lab);
        entityManager.persist(draft);
        return new LabCreatedResponse(lab.getId(), draft.getId());
    }
}
