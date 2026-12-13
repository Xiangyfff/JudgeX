package com.judgex.service;

import com.judgex.repo.SubmissionMapper;
import com.judgex.web.dto.Dto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProgressSnapshotService {
    public record Snapshot(int attempt, Dto.SubmissionDetail detail) {}
    private final SubmissionMapper submissions;

    public ProgressSnapshotService(SubmissionMapper submissions) {
        this.submissions = submissions;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot load(long id, boolean initial) {
        var row = submissions.find(id).orElse(null);
        if (row == null) return null;
        return new Snapshot(submissions.attemptOf(id), new Dto.SubmissionDetail(row,
                initial ? submissions.source(id) : "", submissions.compileOutput(id), submissions.results(id)));
    }
}
