package com.ai.assistance.operit.pi

import com.ai.assistance.operit.data.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyRescueAccountHistoryTest {
    private val user = ChatMessage(sender = "user", content = "question", timestamp = 1)
    private val answer = ChatMessage(sender = "ai", content = "answer", timestamp = 2,
        provider = "deepseek-account", modelName = "fixture-model")

    @Test fun importsOnlyAnOrderedCompleteLegacyAccountTurn() {
        val seed = legacyRescueAccountSeed(listOf(user, answer))
        assertEquals(listOf("user", "assistant"), seed.map { it.role })
        assertEquals(listOf("question", "answer"), seed.map { it.content })
        assertEquals(listOf(1L, 2L), seed.map { it.timestamp })
    }

    @Test fun refusesToGuessAtMissingProviderMixedTurnsOrVariants() {
        assertTrue(legacyRescueAccountSeed(listOf(user, answer.copy(provider = ""))).isEmpty())
        assertTrue(legacyRescueAccountSeed(listOf(user, answer, user.copy(timestamp = 3),
            answer.copy(provider = "deepseek", timestamp = 4))).isEmpty())
        assertTrue(legacyRescueAccountSeed(listOf(user, answer.copy(variantCount = 2))).isEmpty())
        assertTrue(legacyRescueAccountSeed(listOf(user)).isEmpty())
        assertTrue(legacyRescueAccountSeed(listOf(user, answer.copy(timestamp = 1))).isEmpty())
    }
}
