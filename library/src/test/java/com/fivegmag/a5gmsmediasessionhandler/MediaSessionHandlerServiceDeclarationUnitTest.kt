package com.fivegmag.a5gmsmediasessionhandler

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.fivegmag.a5gmsmediasessionhandler.service.MediaSessionHandlerMessengerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The Media Session Handler runs as a service of the platform that the applications and the Media Player bind to. What a unit test of the JVM shows is what the
 * library declares: the class is an Android service that returns a binder when it is bound, and the manifest of the library declares it, exported, with the action that the
 * clients bind with. That a client binds to it and that it keeps running in the background without an activity is what a device shows, which no test of this module
 * runs (the module has no instrumented tests and no Robolectric).
 */
class MediaSessionHandlerServiceDeclarationUnitTest {
    private fun declared(name: String): Element {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val services = document.getElementsByTagName("service")
        return (0 until services.length).map { services.item(it) as Element }.single { it.getAttribute("android:name") == name }
    }

    // Clause 12.2.1: the Media Session Handler "is considered to run as a service in the background". It is a bound service: the class is a Service, its onBind() gives the
    // binder of the messenger that the clients send the M6 and M11 messages to, and the manifest of the library declares it as a service that other applications can
    // bind to, by the action of the Media Session Handler
    @Test
    fun case_f14b304d239d_theMediaSessionHandlerIsAnExportedBoundServiceOfTheLibraryThatTheClientsBindToByItsAction() {
        assertTrue(Service::class.java.isAssignableFrom(MediaSessionHandlerMessengerService::class.java))
        assertEquals(IBinder::class.java, MediaSessionHandlerMessengerService::class.java.getDeclaredMethod("onBind", Intent::class.java).returnType)
        val service = declared(".service.MediaSessionHandlerMessengerService")
        assertEquals("true", service.getAttribute("android:exported"))
        val actions = service.getElementsByTagName("action")
        assertEquals(listOf("com.fivegmag.a5gmsmediasessionhandler.Service"), (0 until actions.length).map { (actions.item(it) as Element).getAttribute("android:name") })
    }
}
