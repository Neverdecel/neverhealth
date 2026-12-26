# Third-party notices

The license in [LICENSE](LICENSE) covers the code of neverhealth. It does not cover the parts below. Each
part keeps its own license.

## Files in this repository

| File | Owner | License |
|---|---|---|
| `android/gradlew`, `android/gradlew.bat`, `android/gradle/wrapper/gradle-wrapper.jar` | The Gradle authors | [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0) |

## Libraries in the phone app

Gradle downloads these libraries during the build. This repository does not hold them. The APK contains
them.

| Library | License |
|---|---|
| [Polar BLE SDK](https://github.com/polarofficial/polar-ble-sdk) 9.0.0 | © Polar Electro Oy, [Polar SDK license](https://github.com/polarofficial/polar-ble-sdk/blob/master/Polar_SDK_License.txt) |
| [Lazysodium for Android](https://github.com/terl/lazysodium-android) | Mozilla Public License 2.0 |
| [libsodium](https://github.com/jedisct1/libsodium) (in Lazysodium) | ISC |
| [JNA](https://github.com/java-native-access/jna) | Apache License 2.0 or LGPL 2.1 or later |
| [libffi](https://github.com/libffi/libffi) (in JNA) | MIT |
| [Protocol Buffers](https://github.com/protocolbuffers/protobuf) (javalite) | BSD 3-Clause |
| [Gson](https://github.com/google/gson), Guava ListenableFuture, Error Prone annotations, FlatBuffers, [OkHttp](https://github.com/square/okhttp), Okio, Retrofit, RxJava, Apache Commons IO, Kotlin, kotlinx.coroutines, JetBrains annotations, AndroidX and Jetpack Compose | Apache License 2.0 |
| [Public Suffix List](https://publicsuffix.org/) (in OkHttp) | Mozilla Public License 2.0 |
| [Reactive Streams](https://github.com/reactive-streams/reactive-streams-jvm) | CC0 1.0 |

**The Polar BLE SDK is not open source.** The MIT license of this repository does not cover it. The Polar SDK
license applies to each APK that contains the SDK. Among other things, it does not permit the use of the names or
logos of Polar as the name of an app, or in a way that shows a relation with Polar.

**Never share an APK from `neverhealth phone-setup`.** It holds the secret token of your bucket and your body
data. A person who wants the app builds it from the source code with their own settings.

An APK of the [release page](https://github.com/Neverdecel/neverhealth/releases) has no settings and no token. It holds the
texts of all licenses in `assets/licenses.txt`, and each release has the same file.

## Python packages

`uv sync` downloads the Python packages. This repository does not hold them. `uv.lock` lists them with
their versions.

## Names

Polar, Polar Loop, Polar Flow, AccessLink, Nightly Recharge and SleepWise are names of Polar Electro Oy.
WHOOP is a name of WHOOP, Inc. This project uses these names only to describe the band, the data and
other products. It is not affiliated with, or endorsed by, these companies.
