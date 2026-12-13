package com.judgex.service;

import com.judgex.common.ApiException;
import com.judgex.repo.ProblemVersionMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProblemVersionService {
    private final ProblemVersionMapper versions;

    public ProblemVersionService(ProblemVersionMapper versions) {
        this.versions = versions;
    }

    // Lock the parent before editing cases, even if a replacement deletes every old row.
    @Transactional(propagation = Propagation.MANDATORY)
    public void revise(long id, Runnable edit) {
        if (versions.advance(id) != 1) {
            throw ApiException.notFound("problem");
        }
        edit.run();
        if (versions.snapshot(id) != 1) {
            throw new IllegalStateException("Missing problem revision " + id);
        }
        versions.copyCases(id);
    }
}
