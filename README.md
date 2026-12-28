# MangaPop

MangaPop is a free, open-source Android app by Raad Abujabal for translating manga and other reading material directly on the screen. It was developed with the assistance of AI tools.

## Download MangaPop 2.1.0

- [Android APK](https://github.com/Raad-Abujabal/MangaPop/releases/download/v2.1.0/MangaPop-v2.1.0.apk)
- [Windows update utility](https://github.com/Raad-Abujabal/MangaPop/releases/download/v2.1.0/MangaPop-Update-2.1.0.exe)
- [Release notes and source archives](https://github.com/Raad-Abujabal/MangaPop/releases/tag/v2.1.0)

Android 8 or later. The downloadable APK is signed with the CI test certificate and uses a separate application ID; it is intended for fresh installations. Existing locally signed installations need the same local signing identity for in-place updates. Do not uninstall an existing copy to resolve a signing conflict.

See the [changelog](CHANGELOG.md), [performance report](PERFORMANCE_REPORT.md) and [benchmark protocol](BENCHMARK.md). Translation quality and speed depend on the provider, network and page content. The project remains under active development.

## What is in this version

- Screen capture and an overlay for displaying translated text.
- Text recognition using Google ML Kit.
- Translation through a network service, with an optional Gemini vision mode that requires the user's own API key.
- A floating control and an optional accessibility service used to respond to scrolling.
- Shortcuts to reading websites.

Screen capture and accessibility features require Android permissions. Depending on the selected mode, text or images can be sent to third-party services for processing. Review the service's terms and privacy policy before using it, and never commit an API key to a repository.

## Built with

Kotlin, Android SDK, Gradle, Google ML Kit, OkHttp and Gson. The project declares version 2.1.0, minimum Android 8.0 (API 26), and compile SDK 34.

## Build

Open the project in Android Studio with JDK 17 and Android SDK 34. Alternatively, run:

```shell
./gradlew testDebugUnitTest assembleDebug
```

On Windows, use `gradlew.bat` instead. Gradle may need network access to download dependencies. A phone or emulator is needed to check actual capture, permissions and translation behavior.

## Project story

I started MangaPop to explore a more convenient way to read and translate manga on Android. It is an open-source project, and I am continuing to improve performance and live translation quality. The project was developed with assistance from AI.

## License

The project code is available under the MIT License; third-party dependencies and the Gradle wrapper retain their own licenses.

