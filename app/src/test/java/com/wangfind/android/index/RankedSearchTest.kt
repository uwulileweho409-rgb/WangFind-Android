package com.wangfind.android.index

import com.wangfind.android.model.Entry
import org.junit.Test

class RankedSearchTest {
    @Test fun productionPredicateIsTheOneUsedInTheRankedExperiment() {
        val sql = "SELECT id FROM files WHERE root=? AND ${SearchPlanSql.FULL_FTS}"
        val observed = SearchPlanSql.candidate(sql, SearchPlanVariant.RANKED, 2)
        check(observed == "SELECT id FROM files NOT INDEXED WHERE root=? AND ${RankedSearch.MATCH}")
    }

    @Test fun requireActualLargeTableSizeEvenIfAutoincrementIsHigh() {
        check(!RankedSearch.largeEnough(-1))
        check(!RankedSearch.largeEnough(100_000))
        check(!RankedSearch.largeEnough(499_999))
        check(RankedSearch.largeEnough(500_000))
        check(RankedSearch.largeEnough(3_000_000_000L))
    }

    @Test fun shortClusteredSmallAndOutOfOrderSamplesSkipTheSecondAttempt() {
        fun eligible(vararg ids: Long) = RankedSearch.likelyFull(ids.map { Entry("/wf/$it", "x", id = it) })
        check(!eligible())
        check(!eligible(20_000, 19_750, 19_500))
        check(!eligible(12_288, 12_160, 12_032, 11_904))
        check(eligible(12_289, 12_161, 12_033, 11_905))
        check(!eligible(20_000, 19_999, 19_900, 19_745))
        check(eligible(20_000, 19_999, 19_900, 19_744))
        check(eligible(20_000, 19_999, 19_900, 17_952))
        check(!eligible(20_000, 19_999, 19_900, 17_951))
        check(!eligible(20_000, 19_999, 19_999, 19_500))
        check(!eligible(20_000, 19_990, 19_999, 19_500))
        check(eligible(*LongArray(72) { 20_000L - it * 4 }))
        check(!eligible(*LongArray(73) { 20_000L - it * 4 }))
    }
}
