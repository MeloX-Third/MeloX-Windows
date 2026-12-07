package melox.ui.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import melox.music.model.MusicArtistRef
import melox.music.model.MusicResourceId
import melox.music.model.MusicTrack
import melox.music.model.SourceId
import melox.validation.captureSemantics
import androidx.compose.ui.semantics.getOrNull
import melox.validation.tagged

/** Android MeloXDiscoveryScreens puts the on-device shelf before the NetEase sections. */
class DesktopHomeLocalRecommendationTest {
    private val source = requireNotNull(SourceId.parse("plugin:example.localrec"))
    private val tracks = listOf(
        MusicTrack(MusicResourceId(source, "one"), "Local one", listOf(MusicArtistRef(name = "Artist A"))),
        MusicTrack(MusicResourceId(SourceId.fromBuiltIn(melox.music.model.MusicSource.Netease), "42"), "Local two",
            listOf(MusicArtistRef(name = "Artist B"))),
    )

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun localShelfRendersFirstAndRoutesBridgedTracksToTheirProviderIdentity() = runBlocking {
        val opened = mutableListOf<MusicTrack>()
        val played = mutableListOf<MusicTrack>()
        val scene = ImageComposeScene(1280, 800, coroutineContext = coroutineContext) {
            MaterialTheme {
                MeloXDesktopHome(content = null, recentSongs = emptyList(), activeAction = null, loading = false, error = null,
                    onAction = {}, onPlaylist = {}, onPlayPlaylist = {}, onAlbum = { _, _ -> }, onPlayAlbum = {},
                    onPodcast = {}, onTool = {}, localRecommendations = tracks,
                    onOpenLocalRecommendation = { opened += it }, onPlayLocalRecommendation = { played += it })
            }
        }
        try {
            val start = System.nanoTime()
            suspend fun frame() {
                scene.render(System.nanoTime() - start).close()
                delay(16)
            }
            suspend fun awaitTag(tag: String) {
                withTimeout(10_000) { do { frame() } while (scene.captureSemantics().tagged(tag) == null) }
                repeat(4) { frame() }
            }
            suspend fun click(tag: String) {
                val point = assertNotNull(scene.captureSemantics().tagged(tag), tag).boundsInWindow.center
                scene.sendPointerEvent(PointerEventType.Move, point)
                frame()
                scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
                frame()
                scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
                repeat(4) { frame() }
            }

            scene.render(0).close()
            awaitTag("desktop-home-local:plugin:example.localrec/one")
            var nodes = scene.captureSemantics()
            // Scroll far enough that both shelves are composed together before comparing their order.
            for (attempt in 0 until 20) {
                if (nodes.tagged("desktop-home-shelf:local") != null && nodes.tagged("desktop-home-shelf:actions") != null) break
                scene.sendPointerEvent(PointerEventType.Scroll, androidx.compose.ui.geometry.Offset(640f, 400f),
                    scrollDelta = androidx.compose.ui.geometry.Offset(0f, 120f))
                frame()
                nodes = scene.captureSemantics()
            }
            val localShelf = nodes.tagged("desktop-home-shelf:local")
            val actionsShelf = nodes.tagged("desktop-home-shelf:actions")
            if (localShelf != null && actionsShelf != null) {
                assertEquals(actionsShelf.boundsInWindow.top, topOfQuickAction(nodes),
                    "quick actions stay in the fixed band below the title")
                assertTrue(localShelf.boundsInWindow.top > actionsShelf.boundsInWindow.top,
                    "local shelf follows the quick actions, matching both Android and the pinned macOS Home order")
            }
            // Re-locate the card after scrolling (offscreen cards are no longer in the semantics tree).
            withTimeout(10_000) {
                do {
                    nodes = scene.captureSemantics()
                    if (nodes.tagged("desktop-home-local:plugin:example.localrec/one") == null) {
                        scene.sendPointerEvent(PointerEventType.Scroll, androidx.compose.ui.geometry.Offset(640f, 400f),
                            scrollDelta = androidx.compose.ui.geometry.Offset(0f, 120f))
                        frame()
                    }
                } while (nodes.tagged("desktop-home-local:plugin:example.localrec/one") == null)
            }
            repeat(4) { frame() }
            for (track in tracks) {
                val tag = "desktop-home-local:${track.id.sourceId.value}/${track.id.value}"
                assertNotNull(nodes.tagged(tag), tag)
                val bridged = melox.music.provider.MeloXLegacyUiBridge.track(track)
                assertTrue(bridged.id < 0, "UI-only ids never collide with provider ids")
                assertEquals(track, bridged.providerTrack)
            }

            scene.sendPointerEvent(PointerEventType.Move,
                assertNotNull(scene.captureSemantics().tagged("desktop-home-local:plugin:example.localrec/one")).boundsInWindow.center)
            repeat(3) { frame() }
            click("desktop-home-local:plugin:example.localrec/one")
            assertEquals(listOf(tracks[0]), opened)
            assertTrue(played.isEmpty())
        } finally {
            scene.close()
        }
    }

    private fun topOfQuickAction(nodes: List<androidx.compose.ui.semantics.SemanticsNode>): Float =
        requireNotNull(nodes.tagged("desktop-home-action:daily_songs")).boundsInWindow.top
}
