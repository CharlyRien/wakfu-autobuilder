package me.chosante.autobuilder.genetic.wakfu

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * [familyPrefixBudget] (CERTIFIER_VERSION 65): the max-damage certificate's pure-DI / pure-mastery sublimation budgets price
 * each family as an ORDERED prefix of its marginal units, as the model sockets it (copy_j ≤ copy_{j−1}).
 */
class FamilyPrefixBudgetTest {
    @Test
    fun `a rising second marginal is never credited alone`() {
        // Carnage III at level 110: one shard 49, two shards 99 (the second adds 50). The k-largest pricing gave best[1] = 50.
        val carnage = listOf(49L, 50L)
        val burn = listOf(12L, 4L)
        val best = familyPrefixBudget(listOf(carnage, burn), cap = 10)
        assertThat(best.toList()).containsExactly(0L, 49L, 99L, 111L, 115L)
    }

    @Test
    fun `non-increasing marginals keep the sorted prefix`() {
        val families = listOf(listOf(12L, 12L, 4L), listOf(24L), listOf(10L, 3L))
        val sorted = families.flatten().sortedDescending()
        val expected = (0..minOf(sorted.size, 4)).map { k -> sorted.take(k).sum() }
        assertThat(familyPrefixBudget(families, cap = 4).toList()).isEqualTo(expected)
    }

    @Test
    fun `matches an exhaustive search over prefix lengths and never exceeds the sorted prefix`() {
        val rnd = Random(65)
        repeat(300) {
            val families = List(rnd.nextInt(0, 5)) { List(rnd.nextInt(1, 4)) { rnd.nextLong(-20L, 60L) } }
            val cap = rnd.nextInt(0, 8)
            val best = familyPrefixBudget(families, cap)
            val total = families.sumOf { it.size }
            assertThat(best.size).isEqualTo(minOf(total, cap) + 1)
            val sorted = families.flatten().filter { it > 0 }.sortedDescending()
            for (k in best.indices) {
                assertThat(best[k]).describedAs("families=%s k=%d", families, k).isEqualTo(bruteForce(families, k))
                assertThat(best[k]).isLessThanOrEqualTo(sorted.take(k).sum())
                if (k > 0) assertThat(best[k]).isGreaterThanOrEqualTo(best[k - 1])
            }
        }
    }

    private fun bruteForce(
        families: List<List<Long>>,
        k: Int,
    ): Long {
        fun go(
            i: Int,
            left: Int,
        ): Long {
            if (i == families.size) return 0L
            var best = Long.MIN_VALUE
            for (j in 0..minOf(families[i].size, left)) {
                best = maxOf(best, families[i].take(j).sum() + go(i + 1, left - j))
            }
            return best
        }
        return go(0, k)
    }
}
