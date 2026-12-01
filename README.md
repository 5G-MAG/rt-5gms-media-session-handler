<p align="center">
  <img src=".github/banner.svg" width="100%" alt="Reference Tools · 5G Media Streaming (5GMS) Architecture: 5GMS Media Session Handler">
</p>

<p align="center">
  An Android implementation of the downlink 5GMS Media Session Handler, a 5GMS Client component
  defined in ETSI TS 126.501.
</p>

<p align="center">
  <img alt="Status" src="https://img.shields.io/endpoint?url=https%3A%2F%2Fwww.5g-mag.com%2Fbadges%2Fstatus%2Frt-5gms-media-session-handler.json">
  <a href="https://github.com/5G-MAG/rt-5gms-media-session-handler/releases"><img alt="Version"
    src="https://img.shields.io/github/v/release/5G-MAG/rt-5gms-media-session-handler?label=Version"></a>
  <a href="License.md"><img alt="License: 5G-MAG Public License v1.0"
    src="https://img.shields.io/badge/License-5G--MAG%20PL%20v1.0-blue"></a>
</p>

<p align="center">
  <a href="https://www.5g-mag.com/reference-tools/5gms/">Project page</a> &nbsp;&middot;&nbsp;
  <a href="https://github.com/5G-MAG/rt-5gms-media-session-handler/issues">Issues</a> &nbsp;&middot;&nbsp;
  <a href="https://www.5g-mag.com/contributing">Contributing</a>
</p>

---

## At a glance

|  |  |
|---|---|
| **Implements** | ETSI TS 126.501 (no version stated in the repository) |
| **Part of** | [5G Media Streaming (5GMS) Architecture](https://www.5g-mag.com/reference-tools/5gms/), alongside [cmcd-toolkit](https://github.com/5G-MAG/cmcd-toolkit), [rt-5gc-service-consumers](https://github.com/5G-MAG/rt-5gc-service-consumers), [rt-5gms-application](https://github.com/5G-MAG/rt-5gms-application), [rt-5gms-application-function](https://github.com/5G-MAG/rt-5gms-application-function), [rt-5gms-application-provider](https://github.com/5G-MAG/rt-5gms-application-provider), [rt-5gms-application-server](https://github.com/5G-MAG/rt-5gms-application-server), [rt-5gms-common-android-library](https://github.com/5G-MAG/rt-5gms-common-android-library), [rt-5gms-examples](https://github.com/5G-MAG/rt-5gms-examples), [rt-5gms-media-stream-handler](https://github.com/5G-MAG/rt-5gms-media-stream-handler), [rt-cmmf-encoder](https://github.com/5G-MAG/rt-cmmf-encoder), [rt-media-origin](https://github.com/5G-MAG/rt-media-origin) |

## Introduction

This repository is the downlink 5GMS Media Session Handler for Android. It is an Android library (module `library`,
`com.fivegmag:a5gmsmediasessionhandler`) that an application embeds, and a standalone application (module `app`) built on
that library. It retrieves its
configuration, the Service Access Information, from the
[5GMSd AF](https://github.com/5G-MAG/rt-5gms-application-function) at reference point M5d, and uses
it to activate and exploit the 5GMSd features currently provisioned. Through M6 it exposes APIs to
the 5GMSd-Aware Application and to the Media Player for downlink streaming.

More information is on the [project page](https://www.5g-mag.com/reference-tools/5gms/).

### About the implementation

The Media Session Handler is implemented as an Android Messenger Service. It communicates over
Inter Process Communication (IPC) with other Android libraries and applications, such as the
[Media Stream Handler](https://github.com/5G-MAG/rt-5gms-media-stream-handler) and the
[5GMSd-Aware Application](https://github.com/5G-MAG/rt-5gms-application).

### 3GPP Service URLs

The Media Session Handler is the URL handler for `launch.3gppservices.org` and the initial path element `/ms`
(TS 26.512 clause 4.8.3.1), declared by the intent filter of `ServiceUrlActivity`. An application requests a
URL with an `ACTION_VIEW` intent addressed to this package (an implicit intent also offers the browsers). The
extra `launchClientMessenger` carries the Messenger that the application registered, so that the launch is
the one of that client and playback is triggered in its Media Stream Handler; the HTTP status of clause 4.8.3.4
is the extra `httpResponseCode` of the activity result. Without the extra the invoker is anonymous: only media
session handling is initiated. A URL that asks for a Media Stream Handler is run with the client that has registered
when there is exactly one (a design choice: TS 26.512 clause 4.8.3.3 does not say how to find a Media Stream Handler);
with none or several registered it is refused with 501. The
Media Stream Handler library offers `serviceUrlIntent()` for this.

## Embedding the Media Session Handler in an application

Design choice, not specification: how the Media Session Handler is packaged is not specified. TS 26.512 V19.3.0 clause 4.8.3.1
says that the Media Session Handler registers as the URL handler by an intent filter, "e.g., by declaring an intent filter in the
application manifest" (the intent filter in the manifest is what the library does). I know of no clause that says whether the
Media Session Handler is a separate application, a library or a component of another application; that this repository offers
a library is our choice, so that users need not install two applications.

### Integration steps for an application developer

1. Publish the library to the local Maven repository (`./gradlew publishToMavenLocal`, as for the other 5G-MAG libraries), and
   have `mavenLocal()` in the repositories of the application.
2. Add the dependency to the `build.gradle` of the application:

````
dependencies {
    implementation 'com.fivegmag:a5gmsmediasessionhandler:1.4.0'
}
````

Nothing else. The manifest merger adds the following to the application, and no launcher activity:

* `ServiceUrlActivity`, the URL handler of `http(s)://launch.3gppservices.org/ms` (clause 4.8.3.1),
* the exported Messenger service `MediaSessionHandlerMessengerService` (action `com.fivegmag.a5gmsmediasessionhandler.Service`),
* the permissions `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `READ_PHONE_STATE`, `ACCESS_FINE_LOCATION` and
  `ACCESS_BACKGROUND_LOCATION`.

The [Media Stream Handler](https://github.com/5G-MAG/rt-5gms-media-stream-handler) of the same application then binds to the
Messenger service in its own package; the Messenger IPC is the same as with the standalone application. The launcher activity,
the about screen and the license screen are only in the standalone application (module `app`).

### What the application still decides

* `android:usesCleartextTraffic` is an attribute of the application, not set by the library. The standalone application sets it
  to `true`. An application that reaches the Media AF at reference point M5 over plain HTTP (a lab set-up) needs its own
  setting or network security configuration; Android refuses cleartext traffic by default for the target SDK of the library.
* `minSdk` of the application must be 29 or higher (the manifest merger refuses a lower one).
* The configuration file of the library is the asset `a5gmsmediasessionhandler.properties.xml` (in the standalone
  application it was `config.properties.xml`; the name is now specific to the library so that it cannot collide with a file of
  the application). An application can supply an asset of the same name to replace it (unverified: the precedence of assets of
  the application over those of a library is the behaviour of the Android Gradle plugin as I know it; not tested here).
* Permissions that the application does not want can be removed with `tools:node="remove"` in its manifest; the related
  functions (the location filter of a metrics reporting configuration) then do not work.

### Consequences of embedding

Verified in the build of the sample application (see the README of [rt-5gms-application](https://github.com/5G-MAG/rt-5gms-application)):
the merged manifest has the intent filter on `ServiceUrlActivity`, the service and the permissions, and the APK contains the
configuration asset.

Not verified, because it needs a device or depends on the platform:

* Two applications that both embed the library both register the URL handler for `launch.3gppservices.org/ms`. An implicit
  `ACTION_VIEW` intent may then show the system chooser (browsers are offered as well, as the filter is `BROWSABLE` for
  `http` and `https`). The Media Stream Handler addresses the package explicitly, so for its own requests no chooser appears.
* An application with the embedded library and the standalone application installed both offer the handler. The Media Stream
  Handler uses the embedded one (see its README).
* The Media Session Handler runs in the process of the application; its Messenger service is exported, as in the standalone
  application. The library and the Media Stream Handler both use `EventBus.getDefault()` in that process; the event classes are
  distinct (I found no event type posted by one and handled by the other), but this was not tested at run time.
* `ACCESS_BACKGROUND_LOCATION` and `READ_PHONE_STATE` are added to the application. Whether an app store requires a
  declaration for them was not checked.

### Handling 3GPP Service URLs in an application that embeds the library

What is specification text and what is our design:

* Specification, TS 26.510 V19.2.0 clause 6.2: a 3GPP Service URL has the form `http[s]://launch.3gppservices.org/{service}/{service_id}?{query_parameters}][#{fragment}]`,
  with the authority `launch.3gppservices.org` (listing 6.2-1 gives the ABNF). Clause 6.3: "Requests for 3GPP Service URLs from
  Media-aware Applications shall be handled by the Media Session Handler at reference point M6." and "Requests for 3GPP Service
  URLs from other applications shall be handled by the Media Session Handler."
* Specification, clause 6.3: "To cater for cases where a Media Session Handler is not present in a UE, the network shall
  provide a resolution of the 3GPP Service URL, for example to a service endpoint provided by the Media AF, that provides the
  invoking application with a resource that it is able to process ... If this resolution yields a new URL, the service endpoint
  shall respond with an HTTP redirect to this new URL; otherwise, an appropriate HTTP error response shall be returned."

The flow below is our design for a general over-the-top (OTT) application:

1. **Detection.** The application decides, by the syntax of clause 6.2 (scheme `http` or `https`, host `launch.3gppservices.org`),
   whether a URL is a 3GPP Service URL. There is no dedicated helper for this in the library. What exists is
   `ServiceUrlParser.parse(url)` (package `com.fivegmag.a5gmsmediasessionhandler.controller`), which decomposes a URL; its
   `reason` is `NOT_A_3GPP_SERVICE_URL` when the URL does not have the form of clause 6.2, so
   `ServiceUrlParser.parse(url).reason != ServiceUrlReason.NOT_A_3GPP_SERVICE_URL` is the syntax check (the other reasons
   say that the service type is not `ms` or that its parameters are invalid; such a URL is still a 3GPP Service URL).
   Any other URL goes to the normal player of the application.
2. **Hand-over (the M6 role).** The library has no API of its own for an application: the Messenger IPC is addressed by the
   Media Stream Handler. The existing way to hand a Service URL to the embedded Media Session Handler is the
   `MediaSessionHandlerAdapter` of the Media Stream Handler library: `launchServiceUrl(serviceUrl)` (a Messenger message; the HTTP
   status goes to the `GeneralSessionListener`) or `serviceUrlIntent(serviceUrl)` (an `ACTION_VIEW` intent to start for a result;
   `ServiceUrlIntents.statusOf(result)` gives the status). Both need the connection to the Media Session Handler to be established
   (the callback of `initialize()`). The sample application uses both in its `DetailActivity`.
3. **URLs opened from outside.** The intent filter of `ServiceUrlActivity` in the library manifest lets a URL opened by another
   application or from a browser reach the package of the application. Such a request has no client Messenger: only media session
   handling is initiated. A URL that asks for a Media Stream Handler is run with the client that has registered when there is
   exactly one, else it is refused with 501 (see above).
4. **No Media Session Handler or no 5G.** A plain HTTP fetch of the URL is resolved by the network (clause 6.3, quoted above).
   Our Media AF offers a resolver at `/3gpp-service-url/resolve?url=...` on its M5 server (the text names no endpoint and no status
   code; this is our choice, see the comment in `src/mediaaf/service-url.c` of the application function).
5. **Playback.** The Media Stream Handler adapter of the application is needed for playback. Without it only media session
   handling (Service Access Information, reporting, policy, network assistance) happens; no media is played.

## Specification

The repository names ETSI TS 126.501 but no version.

Clause-by-clause coverage, and what is still absent, is recorded on the project page rather than
here: <https://www.5g-mag.com/reference-tools/5gms/>

## Install dependencies

The Media Session Handler needs the
[Common Android Library](https://github.com/5G-MAG/rt-5gms-common-android-library) to run. It is
declared as a Maven dependency in the `build.gradle` of the `library` module:

````
dependencies {
   implementation 'com.fivegmag:a5gmscommonlibrary:1.4.0'
}
````

The version number (`1.4.0` in the example above) might differ, depending on the version of the
Media Session Handler.

Install the library by following the installation guide in its README, and publish it to the local
Maven repository:

* [Common Android Library](https://github.com/5G-MAG/rt-5gms-common-android-library#publish-to-local-maven-repository)

## Downloading

Release versions are on the [releases](https://github.com/5G-MAG/rt-5gms-media-session-handler/releases)
page. To get the source, clone the repository:

```
cd ~
git clone https://github.com/5G-MAG/rt-5gms-media-session-handler.git
```

## Building

To generate the `apk` bundles of the standalone application and the `aar` bundles of the library, run this command from the
repository root:

````
./gradlew assemble
````

The `apk` bundles are written to `app/build/outputs/apk`: the debug build in the `debug` folder and
the release build in the `release` folder. The `aar` bundles of the library are in `library/build/outputs/aar`.
To publish the library to the local Maven repository: `./gradlew publishToMavenLocal`. The unit tests are in the `library` module
(`./gradlew testDebugUnitTest`).

## Installing the standalone application

To install the `apk` on an Android device:

1. Connect the Android device to your development machine.
2. Call `adb devices` to list the available Android devices. The output should look like this:

   ````
   List of devices attached
   CQ30022U4R	device
   ````

3. Install the `apk` on the target
   device: `adb -s <deviceID> install -r app/build/outputs/apk/debug/app-debug.apk`. The `-r` option
   reinstalls an existing app and keeps its data.

## Running

The standalone application is not needed by an application that embeds the library. Once installed, the Media Session Handler can be started from the Android app selection screen, or
from the command line: `adb shell am start -n com.fivegmag.a5gmsmediasessionhandler/com.fivegmag.a5gmsmediasessionhandler.MainActivity `

## Development

This project follows the
[Gitflow workflow](https://www.atlassian.com/git/tutorials/comparing-workflows/gitflow-workflow).
The `development` branch is the integration branch for new features, so switch to it before starting
work on a new feature.

## Contributing

Contributions are welcome. How to raise an issue, fork the repository and open a pull request, and
the Contributor License Agreement required before code can be merged, are described at
<https://www.5g-mag.com/contributing>.

## License

Distributed under the 5G-MAG Public License v1.0. See [License.md](License.md).
