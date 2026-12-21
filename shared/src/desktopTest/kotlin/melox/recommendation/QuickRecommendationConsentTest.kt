package melox.recommendation

import kotlin.test.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class QuickRecommendationConsentTest {
    @Test fun withdrawingConsentKeepsQuickUpdateIdleWithoutWritingMoreFeatures()=runBlocking<Unit> {
        LocalRecommendationEngine.revokePersonalizationAndClear()
        val store = LocalRecommendationStore
        try {
            store.setAlgorithmEnabled(true)
            store.setPersonalizationConsent(true)
            store.setConsentAt(77L)
            store.recordPlaybackIfAllowed("synthetic-before","Synthetic fixture","Fixture artist")
            LocalRecommendationEngine.start()
            withTimeout(2500) {
                while (store.progress.value.stage != LocalAnalysisStage.QuickScoring) delay(10)
            }
            assertEquals(1,store.readFeatures().size)

            LocalRecommendationEngine.revokePersonalizationAndClear()
            assertFalse(store.hasPersonalizationConsent())
            assertEquals(LocalAnalysisStage.Idle,store.progress.value.stage)
            assertTrue(store.isAlgorithmEnabled()) // revocation intentionally preserves only this preference
            repeat(3) {
                // Simulate a later Windows player callback using synthetic data only.
                store.recordPlaybackIfAllowed("synthetic-after","Synthetic late signal","Fixture artist")
                LocalRecommendationEngine.start()
                delay(100)
                assertEquals(LocalAnalysisStage.Idle,store.progress.value.stage)
                assertTrue(store.readFeatures().isEmpty())
            }
        } finally {
            LocalRecommendationEngine.revokePersonalizationAndClear()
            store.setAlgorithmEnabled(false)
        }
    }
}
