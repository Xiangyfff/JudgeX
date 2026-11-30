package com.judgex.repo;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * The pre-aggregated problem counters.
 *
 * <p>Every increment runs inside the transaction that caused it, so the counters can never
 * drift further than the current transaction: a rolled-back submission rolls back its
 * {@code submissions + 1} too. Redis is not involved at all here — MySQL stays the only
 * truth for statistics, which is why they survive an outage of the cache or the broker.
 */
@Mapper
public interface ProblemStatsMapper {

    /** Creates the zero row for a problem that has never been submitted. */
    int ensure(@Param("problemId") long problemId);

    /** Called once per accepted submission row, inside the create transaction. */
    int incrementSubmissions(@Param("problemId") long problemId);

    /** Called once when a submission enters AC for the first time, inside the verdict transaction. */
    int incrementAccepted(@Param("problemId") long problemId);
}
