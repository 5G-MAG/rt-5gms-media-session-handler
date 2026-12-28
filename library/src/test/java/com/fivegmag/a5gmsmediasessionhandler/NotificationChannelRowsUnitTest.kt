package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicy
import com.fivegmag.a5gmscommonlibrary.models.NetworkAssistanceSession
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.NotificationChannelController
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import org.eclipse.paho.mqttv5.client.IMqttToken
import org.eclipse.paho.mqttv5.client.MqttAsyncClient
import org.eclipse.paho.mqttv5.client.MqttCallback
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions
import org.eclipse.paho.mqttv5.common.MqttMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The client side of the resource update notification channel (clause 10.2 of TS 26.510) with the MQTT client replaced by a recorder: what the Media
 * Session Handler subscribes to when the broker has accepted its connection, and what it does with the messages that arrive on the topics. A connection to a real
 * broker is not made here.
 */
class NotificationChannelRowsUnitTest {
    private val callbacks = ArrayList<MqttCallback>()
    private val subscribed = ArrayList<String>()
    private val unsubscribed = ArrayList<String>()
    private val connected = ArrayList<MqttConnectionOptions>()
    private val serviceAccessInformation = ArrayList<Pair<Int, ServiceAccessInformation>>()
    private val dynamicPolicies = ArrayList<Triple<Int, DynamicPolicy, String>>()
    private val networkAssistanceSessions = ArrayList<Triple<Int, NetworkAssistanceSession, String>>()
    private lateinit var controller: NotificationChannelController

    @Before
    fun start() {
        // the notifications go to the main thread of the application: here the post runs the block at once
        mockkConstructor(Handler::class)
        every { anyConstructed<Handler>().post(any()) } answers { firstArg<Runnable>().run(); true }
        mockkConstructor(MqttAsyncClient::class)
        every { anyConstructed<MqttAsyncClient>().setCallback(any()) } answers { callbacks.add(firstArg()); Unit }
        every { anyConstructed<MqttAsyncClient>().connect(any<MqttConnectionOptions>()) } answers { connected.add(firstArg()); mockk<IMqttToken>(relaxed = true) }
        every { anyConstructed<MqttAsyncClient>().isConnected } returns true
        every { anyConstructed<MqttAsyncClient>().subscribe(any<String>(), any<Int>()) } answers { subscribed.add(firstArg()); mockk<IMqttToken>(relaxed = true) }
        every { anyConstructed<MqttAsyncClient>().unsubscribe(any<String>()) } answers { unsubscribed.add(firstArg()); mockk<IMqttToken>(relaxed = true) }
        every { anyConstructed<MqttAsyncClient>().disconnectForcibly() } returns Unit
        every { anyConstructed<MqttAsyncClient>().close() } returns Unit
        controller = NotificationChannelController(
            { client, resource -> serviceAccessInformation.add(client to resource) },
            { client, resource, reason, _ -> dynamicPolicies.add(Triple(client, resource, reason)) },
            { client, resource, reason, _ -> networkAssistanceSessions.add(Triple(client, resource, reason)) }
        )
    }

    @After
    fun stop() {
        controller.reset()
        unmockkConstructor(MqttAsyncClient::class)
        unmockkConstructor(Handler::class)
    }

    private fun arrive(topic: String, payload: String) = callbacks.last().messageArrived(topic, MqttMessage(payload.toByteArray()))

    // Clause 10.2.2: "The Media Session Handler shall at least subscribe to the {externalServiceId} topic" (the root topic, enabling the reception of all common
    // notification messages of the Provisioning Session), and to the sub-topic {externalServiceId}/{resourceId} of a resource that it created; the subscriptions
    // are made when the broker has accepted the connection and again after a reconnection
    @Test
    fun case_0c00758523ea_b967ae1c3bb9_0dda9c599ffc_theRootTopicIsSubscribedWhenTheConnectionIsMadeAndTheSubTopicsOfItsResourcesToo() {
        controller.connect(7, "mqtts://broker.example:8883", "service-42")
        assertEquals(1, connected.size)
        // nothing is subscribed before the broker has accepted the connection
        assertTrue(subscribed.isEmpty())
        callbacks.last().connectComplete(false, "ssl://broker.example:8883")
        assertEquals(listOf("service-42"), subscribed)
        controller.subscribe(7, "dp-1")
        controller.subscribe(7, "na-1")
        assertEquals(listOf("service-42", "service-42/dp-1", "service-42/na-1"), subscribed)
        // the connection is made again: the root topic and the sub-topics of the resources that still exist are subscribed again
        subscribed.clear()
        controller.unsubscribe(7, "na-1")
        assertEquals(listOf("service-42/na-1"), unsubscribed)
        callbacks.last().connectComplete(true, "ssl://broker.example:8883")
        assertEquals(listOf("service-42", "service-42/dp-1"), subscribed)
    }

    // Clause 10.2.3: a NotificationMessage with a type, a reason, an entity tag and the one resource that the type names; a Service Access Information update on the
    // common topic is handed to the Service Access Information handling of the client that subscribed
    @Test
    fun case_b967ae1c3bb9_aServiceAccessInformationUpdateOnTheCommonTopicIsHandedToTheClient() {
        controller.connect(7, "mqtts://broker.example:8883", "service-42")
        arrive(
            "service-42",
            """{"type":"NOTIFICATION_SERVICE_ACCESS_INFORMATION","reason":"NOTIFICATION_REASON_PROVISIONING_UPDATE","entityTag":"\"abc\"","date":"2026-10-28T10:30:00Z",
            "serviceAccessInformation":{"provisioningSessionId":"ps1","streamingAccess":{"entryPoints":[{"locator":"http://as.example/m.mpd"}]}}}"""
        )
        assertEquals(1, serviceAccessInformation.size)
        assertEquals(7, serviceAccessInformation.single().first)
        assertEquals("ps1", serviceAccessInformation.single().second.provisioningSessionId)
        assertEquals("http://as.example/m.mpd", serviceAccessInformation.single().second.streamingAccess!!.entryPoints!!.single().locator)
        assertTrue(dynamicPolicies.isEmpty() && networkAssistanceSessions.isEmpty())
    }

    // Clause 10.2.3 tables 10.2.3-1 and 10.2.3-2: the type names the resource; a message of a type whose resource is absent, and a payload that is no
    // NotificationMessage, are dropped
    @Test
    fun case_aa47b70b9ce9_01a937744174_aMessageIsHandledAccordingToItsTypeAndAMalformedOneIsDropped() {
        controller.connect(7, "mqtts://broker.example:8883", "service-42")
        arrive(
            "service-42/dp-1",
            """{"type":"NOTIFICATION_DYNAMIC_POLICY_INSTANCE","reason":"NOTIFICATION_REASON_QOS_MONITORING_RESULTS","entityTag":"\"x\"","date":"2026-10-28T10:30:00Z",
            "dynamicPolicy":{"dynamicPolicyId":"dp-1","sessionId":"s1","policyTemplateId":"pt1","applicationFlowBindings":[]}}"""
        )
        arrive(
            "service-42/na-1",
            """{"type":"NOTIFICATION_NETWORK_ASSISTANCE_SESSION","reason":"NOTIFICATION_REASON_QOS_MONITORING_RESULTS","entityTag":"\"y\"","date":"2026-10-28T10:30:00Z",
            "networkAssistanceSession":{"networkAssistanceSessionId":"na-1","sessionId":"s1","applicationFlowDescription":{"filterMethod":"5_TUPLE"}}}"""
        )
        // a type without its resource, a reason that is missing, and text that is not JSON
        arrive("service-42/dp-1", """{"type":"NOTIFICATION_DYNAMIC_POLICY_INSTANCE","reason":"NOTIFICATION_REASON_QOS_MONITORING_RESULTS"}""")
        arrive("service-42", """{"type":"NOTIFICATION_SERVICE_ACCESS_INFORMATION","serviceAccessInformation":{"provisioningSessionId":"ps1"}}""")
        arrive("service-42", "not json")
        assertEquals(listOf(7 to "dp-1"), dynamicPolicies.map { it.first to it.second.dynamicPolicyId })
        assertEquals("NOTIFICATION_REASON_QOS_MONITORING_RESULTS", dynamicPolicies.single().third)
        assertEquals(1, networkAssistanceSessions.size)
        assertTrue(serviceAccessInformation.isEmpty())
    }
}
