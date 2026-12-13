package com.judgex.repo;

import org.apache.ibatis.annotations.Param;
import java.util.List;

public interface ProblemVersionMapper {
    int advance(@Param("id") long id);
    int snapshot(@Param("id") long id);
    int copyCases(@Param("id") long id);
    long submissionVersion(@Param("submissionId") long submissionId);
    List<ProblemMapper.JudgeCase> judgeCases(@Param("versionId") long versionId);
}
