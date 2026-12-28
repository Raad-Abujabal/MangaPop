# MangaPop

MangaPop is an experimental Android project by Raad Abujabal that explores translating text displayed on the screen, including manga and other reading material. It was developed with the assistance of AI tools.

This is a work in progress. Improving speed, stability and the quality and placement of live translations remains an ongoing challenge. Translation results vary, and the project is not presented as a finished product.

## 2.1.0 performance preview

[Download the 2.1.0 preview](https://github.com/Raad-Abujabal/MangaPop/releases/tag/v2.1.0). The APK is for fresh installations. Locally signed installations must use their existing key for updates.

This branch contains the [performance changes](CHANGELOG.md) and [benchmark protocol](BENCHMARK.md). Test builds use their own application ID. Keep the original signing identity when updating a device. The older release link below is retained for reference.

## Previous download

[Download the experimental Android APK](https://github.com/Raad-Abujabal/MangaPop/releases/tag/v1.8.0-preview). This debug build may not update an installation signed with a different key.

## What is in this version

- Screen capture and an overlay for displaying translated text.
- Text recognition using Google ML Kit.
- Translation through a network service, with an optional Gemini vision mode that requires the user's own API key.
- A floating control and an optional accessibility service used to respond to scrolling.
- Shortcuts to reading websites.

Screen capture and accessibility features require Android permissions. Depending on the selected mode, text or images can be sent to third-party services for processing. Review the service's terms and privacy policy before using it, and never commit an API key to a repository.

## Built with

Kotlin, Android SDK, Gradle, Google ML Kit, OkHttp and Gson. This branch declares version 2.1.0, minimum Android 8.0 (API 26), and compile SDK 34.

## Build

Open the project in Android Studio with JDK 17 and Android SDK 34. Alternatively, run:

```shell
./gradlew testDebugUnitTest assembleDebug
```

On Windows, use `gradlew.bat` instead. Gradle may need network access to download dependencies. A phone or emulator is needed to check actual capture, permissions and translation behavior.

## Project story

I started MangaPop to explore a more convenient way to read and translate manga on Android. It is a personal experiment, and I am still working on improving performance and resolving live translation challenges. The project was developed with assistance from AI.

## License

The project code is available under the MIT License; third-party dependencies and the Gradle wrapper retain their own licenses.

