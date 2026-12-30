package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerMediaTypes
import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.StatusInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.controller.PlayerStatus
import com.fivegmag.a5gmsmediasessionhandler.controller.PlayerStatusController
import com.fivegmag.a5gmsmediasessionhandler.controller.PlayerStatusFailure
import com.fivegmag.a5gmsmediasessionhandler.controller.PlayerStatusResult
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.concurrent.thread

/**
 * The Media Session Handler queries the status of the Media Player at reference point M11d (TS 26.512 clause 12.2.1, item 1: "The ability to query the status
 * of the Media Player at reference point M11d."; clause 13.2.6: "A separate set of Dynamic Status Information is provided for each active downlink media
 * streaming session, indexed by its media delivery session identifier"). The request goes to the Media Stream Handler of the client, whose reply is delivered
 * to the caller of the query. Clause 13.1 leaves the binding to the implementation: the messages are those of the common library.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlayerStatusQueryUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val player = Messenger(Handler(Looper.getMainLooper()) { true })

    // a long timeout for the queries that are answered: only a query that is not answered waits for it, and the tests of those use a short one
    private val controller = PlayerStatusController(sessions, outgoing, 10_000L)

    private fun fromPlayer(what: Int, vararg entries: Pair<String, Any?>, instance: String = "i1"): Message {
        val data = Bundle()
        data.putString(Keys.CLIENT_INSTANCE_ID, instance)
        for ((key, value) in entries) {
            when (value) {
                is String -> data.putString(key, value)
                is Boolean -> data.putBoolean(key, value)
                is Bundle -> data.putBundle(key, value)
                is List<*> -> data.putStringArrayList(key, ArrayList(value.map { it as String }))
                null -> {}
                else -> throw IllegalArgumentException(key)
            }
        }
        return Message.obtain(null, what).also { it.data = data }
    }

    private val clientId = ClientKey.of(fromPlayer(SessionHandlerMessageTypes.GET_PLAYER_STATUS_REPLY))

    private fun session(id: String = "mds-1") {
        sessions[clientId] = ClientSessionData(player, mediaDeliverySessionId = id)
    }

    private fun reply(vararg entries: Pair<String, Any?>) = fromPlayer(SessionHandlerMessageTypes.GET_PLAYER_STATUS_REPLY, *entries)

    private fun status(build: Bundle.() -> Unit): Bundle = Bundle().apply(build)

    // what the Media Stream Handler receives: the bundles of the requests that were sent to the messenger of the client
    private val requests = ArrayList<Bundle>()

    // the Media Stream Handler answers each request with the reply that the test gives for it
    private fun answering(vararg entries: Pair<String, Any?>) {
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_PLAYER_STATUS, any(), any()) } answers {
            requests.add(secondArg())
            controller.handleGetPlayerStatusReply(reply(*entries))
        }
    }

    private fun query(items: List<String> = emptyList(), mediaType: String? = null, timeoutMs: Long? = null, id: String = "mds-1"): PlayerStatusResult = runBlocking {
        if (timeoutMs == null) controller.query(clientId, id, items, mediaType) else controller.query(clientId, id, items, mediaType, timeoutMs)
    }

    // the request goes to the Media Stream Handler of the client with the media delivery session identifier, the items asked for and the media type
    @Test
    fun case_4dd725b75a64_theRequestNamesTheSessionTheItemsAndTheMediaTypeAndGoesToTheMediaStreamHandlerOfTheClient() {
        session()
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { })
        query(listOf(StatusInformation.BUFFER_LENGTH, StatusInformation.STATE), MediaPlayerMediaTypes.AUDIO)
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_PLAYER_STATUS, any(), player) }
        assertEquals("mds-1", requests.single().getString(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER))
        assertEquals(arrayListOf("bufferLength", "state"), requests.single().getStringArrayList(Keys.PLAYER_STATUS_ITEMS))
        assertEquals("audio", requests.single().getString(Keys.MEDIA_TYPE))
    }

    // a query that names no item names none in the request, which asks for all of them
    @Test
    fun case_4dd725b75a64_aQueryWithoutItemsNamesNoneInTheRequest() {
        session()
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { })
        query()
        assertTrue(!requests.single().containsKey(Keys.PLAYER_STATUS_ITEMS))
        assertTrue(!requests.single().containsKey(Keys.MEDIA_TYPE))
    }

    // the reply is delivered to the caller: the state of table 13.2.2-1 as text, the numbers by their types, the arrays of objects as the text that they travel as
    @Test
    fun case_4dd725b75a64_theReplyIsDeliveredWithTheItemsTheirTypesAndTheOnesThatAreNotAvailable() {
        session()
        answering(
            Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true,
            Keys.PLAYER_STATUS to status {
                putString(StatusInformation.STATE, MediaPlayerStates.PLAYING)
                putLong(StatusInformation.AVERAGE_THROUGHPUT, 2_500_000L)
                putDouble(StatusInformation.BUFFER_LENGTH, 7.5)
                putDouble(StatusInformation.MEDIA_TIME, 41.0)
                putString(StatusInformation.AVAILABLE_MEDIA_OPTIONS, "[\"2\",\"3\"]")
                putLong(StatusInformation.OPERATIVE_SERVICE_OPERATION_POINT, -1L)
            },
            Keys.PLAYER_STATUS_UNAVAILABLE_ITEMS to listOf(StatusInformation.LIVE_LATENCY)
        )
        val result = query()
        val status = (result as PlayerStatusResult.Status).status
        assertEquals(MediaPlayerStates.PLAYING, status.state)
        assertEquals(
            mapOf<String, Any>(
                StatusInformation.STATE to "PLAYING", StatusInformation.AVERAGE_THROUGHPUT to 2_500_000L, StatusInformation.BUFFER_LENGTH to 7.5,
                StatusInformation.MEDIA_TIME to 41.0, StatusInformation.AVAILABLE_MEDIA_OPTIONS to "[\"2\",\"3\"]", StatusInformation.OPERATIVE_SERVICE_OPERATION_POINT to -1L
            ),
            status.items
        )
        assertEquals(listOf(StatusInformation.LIVE_LATENCY), status.unavailableItems)
    }

    // table 13.2.6-1: NaN is a value of bufferLength: it is delivered as it is
    @Test
    fun case_4dd725b75a64_aBufferLengthOfNotANumberIsDeliveredAsAValue() {
        session()
        answering(
            Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true,
            Keys.PLAYER_STATUS to status { putDouble(StatusInformation.BUFFER_LENGTH, Double.NaN) }
        )
        val status = (query(listOf(StatusInformation.BUFFER_LENGTH), MediaPlayerMediaTypes.VIDEO) as PlayerStatusResult.Status).status
        assertTrue((status.items.getValue(StatusInformation.BUFFER_LENGTH) as Double).isNaN())
    }

    // an item that the reply does not carry is not made up
    @Test
    fun case_4dd725b75a64_anItemThatTheReplyDoesNotCarryIsNotInTheStatus() {
        session()
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { putString(StatusInformation.STATE, "READY") })
        val status = (query() as PlayerStatusResult.Status).status
        assertEquals(setOf(StatusInformation.STATE), status.items.keys)
        assertEquals(emptyList<String>(), status.unavailableItems)
    }

    // an item that is no item of table 13.2.6-1 is refused before anything is sent: such a request can never be answered
    @Test
    fun case_4dd725b75a64_aQueryForAnItemThatIsNoItemOfTheTableFailsAndSendsNothing() {
        session()
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { })
        val result = query(listOf(StatusInformation.STATE, "bufferlength")) as PlayerStatusResult.Failure
        assertEquals(PlayerStatusFailure.UNKNOWN_ITEM, result.reason)
        assertEquals("bufferlength", result.detail)
        verify(exactly = 0) { outgoing.sendMessage(any(), any(), any()) }
    }

    // the media delivery session is one that this Media Session Handler holds for the client: another identifier fails, and nothing is sent
    @Test
    fun case_4dd725b75a64_aQueryForASessionTheClientDoesNotHaveFailsAndSendsNothing() {
        session("mds-1")
        val result = query(id = "mds-other") as PlayerStatusResult.Failure
        assertEquals(PlayerStatusFailure.NO_MEDIA_DELIVERY_SESSION, result.reason)
        verify(exactly = 0) { outgoing.sendMessage(any(), any(), any()) }
    }

    // a client that has no media delivery session context has no Media Player to ask
    @Test
    fun case_4dd725b75a64_aQueryForAClientWithoutAContextFails() {
        val result = query() as PlayerStatusResult.Failure
        assertEquals(PlayerStatusFailure.NO_MEDIA_DELIVERY_SESSION, result.reason)
        verify(exactly = 0) { outgoing.sendMessage(any(), any(), any()) }
    }

    // the Media Stream Handler refuses (it serves no such session): its reason is given to the caller
    @Test
    fun case_4dd725b75a64_aRefusalOfTheMediaStreamHandlerIsDeliveredWithItsReason() {
        session()
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to false, Keys.ERROR_REASON to "no media delivery session [mds-1]")
        val result = query() as PlayerStatusResult.Failure
        assertEquals(PlayerStatusFailure.REFUSED, result.reason)
        assertEquals("no media delivery session [mds-1]", result.detail)
    }

    // a reply that says that the query was answered but carries no status is no status: it fails and does not invent one
    @Test
    fun case_4dd725b75a64_aReplyThatCarriesNoStatusFails() {
        session()
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true)
        val result = query() as PlayerStatusResult.Failure
        assertEquals(PlayerStatusFailure.REFUSED, result.reason)
    }

    // a Media Stream Handler that does not answer within the timeout: the query fails with no answer, after the time that the caller gave
    @Test
    fun case_4dd725b75a64_aMediaStreamHandlerThatDoesNotAnswerInTimeFailsTheQuery() {
        session()
        val started = System.nanoTime()
        val result = query(timeoutMs = 300) as PlayerStatusResult.Failure
        assertEquals(PlayerStatusFailure.NO_ANSWER, result.reason)
        assertTrue("the query waited for its timeout", (System.nanoTime() - started) / 1_000_000 >= 250)
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_PLAYER_STATUS, any(), player) }
    }

    // the reply of a query that has timed out is ignored, and the next query gets its own reply and not the late one
    @Test
    fun case_4dd725b75a64_aLateReplyIsIgnoredAndTheNextQueryGetsItsOwn() {
        session()
        assertEquals(PlayerStatusFailure.NO_ANSWER, (query(timeoutMs = 100) as PlayerStatusResult.Failure).reason)
        controller.handleGetPlayerStatusReply(
            reply(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { putString(StatusInformation.STATE, "IDLE") })
        )
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { putString(StatusInformation.STATE, "PAUSED") })
        assertEquals("PAUSED", (query() as PlayerStatusResult.Status).status.state)
    }

    // the reply of the Media Stream Handler of another client does not answer the query of this one
    @Test
    fun case_4dd725b75a64_theReplyOfAnotherClientDoesNotAnswerTheQuery() {
        session()
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_PLAYER_STATUS, any(), any()) } answers {
            controller.handleGetPlayerStatusReply(
                fromPlayer(
                    SessionHandlerMessageTypes.GET_PLAYER_STATUS_REPLY, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true,
                    Keys.PLAYER_STATUS to status { putString(StatusInformation.STATE, "PLAYING") }, instance = "i2"
                )
            )
        }
        assertEquals(PlayerStatusFailure.NO_ANSWER, (query(timeoutMs = 200) as PlayerStatusResult.Failure).reason)
    }

    // the reply that names another media delivery session than the query does not answer the query
    @Test
    fun case_4dd725b75a64_theReplyForAnotherSessionDoesNotAnswerTheQuery() {
        session()
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-other", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { putString(StatusInformation.STATE, "PLAYING") })
        assertEquals(PlayerStatusFailure.NO_ANSWER, (query(timeoutMs = 200) as PlayerStatusResult.Failure).reason)
    }

    // the replies of the Media Stream Handler arrive at the message handler of the Media Session Handler, which gives them to the query that waits for them
    @Test
    fun case_4dd725b75a64_theReplyThatArrivesAtTheMessageHandlerAnswersTheQuery() {
        val handler = IncomingMessageHandler(sessions, outgoing)
        session()
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_PLAYER_STATUS, any(), any()) } answers {
            handler.IncomingHandler().handleMessage(
                reply(
                    Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true,
                    Keys.PLAYER_STATUS to status { putString(StatusInformation.STATE, "PRELOADED") }
                )
            )
        }
        val result = runBlocking { handler.queryPlayerStatus(clientId, "mds-1", listOf(StatusInformation.STATE)) }
        assertEquals("PRELOADED", (result as PlayerStatusResult.Status).status.state)
    }

    // two queries for the same session are made one after the other: the second is sent when the first is answered, so that each gets its own reply
    @Test
    fun case_4dd725b75a64_queriesForTheSameSessionAreMadeOneAfterTheOtherAndEachGetsItsOwnReply() {
        session()
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_PLAYER_STATUS, any(), any()) } answers {
            val asked = secondArg<Bundle>().getStringArrayList(Keys.PLAYER_STATUS_ITEMS)!!.single()
            thread {
                Thread.sleep(100)
                controller.handleGetPlayerStatusReply(
                    reply(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { putString(asked, "answer to $asked") })
                )
            }
        }
        val (first, second) = runBlocking {
            val a = async { controller.query(clientId, "mds-1", listOf(StatusInformation.STATE), null, 5_000L) }
            val b = async { controller.query(clientId, "mds-1", listOf(StatusInformation.MEDIA_SETTING), null, 5_000L) }
            a.await() to b.await()
        }
        assertEquals("answer to state", (first as PlayerStatusResult.Status).status.items[StatusInformation.STATE])
        assertEquals("answer to mediaSetting", (second as PlayerStatusResult.Status).status.items[StatusInformation.MEDIA_SETTING])
    }

    // the media delivery session of the client ends (the client unregisters) while a query waits: the query fails at once and does not wait for its timeout
    @Test
    fun case_4dd725b75a64_aQueryThatWaitsFailsAtOnceWhenTheSessionOfTheClientEnds() {
        session()
        val result = runBlocking {
            val waiting = async { controller.query(clientId, "mds-1") }
            delay(150)
            controller.resetClientSession(clientId)
            waiting.await()
        }
        assertEquals(PlayerStatusFailure.NO_MEDIA_DELIVERY_SESSION, (result as PlayerStatusResult.Failure).reason)
    }

    // the query does not touch the state that the Media Session Handler keeps about the playback: the playback state of the session is the one that STATUS_MESSAGE set
    @Test
    fun case_4dd725b75a64_theQueryLeavesThePlaybackStateOfTheSessionAlone() {
        session()
        sessions[clientId]!!.playbackState = "ENDED"
        answering(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "mds-1", Keys.SUCCEEDED to true, Keys.PLAYER_STATUS to status { putString(StatusInformation.STATE, "PLAYING") })
        query()
        assertEquals("ENDED", sessions[clientId]!!.playbackState)
        assertNull(PlayerStatus(emptyMap(), emptyList()).state)
    }
}
