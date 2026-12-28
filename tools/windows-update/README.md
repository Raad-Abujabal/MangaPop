# Offline Windows updater for the 2.1.0 device trial

Use the 64-bit Windows updater only for a local Infinix X6853 test build of MangaPop 2.1.0 (27). It requires Windows 10 with .NET Framework 4.8, ADB from Android Platform Tools, one authorized USB device and the local signing identity originally used on that computer. No Java or Python installation is needed.

Close active screen translation, then start the updater and click the update button. If the original signing folder is missing, use the original Windows account or select the existing local folder. Never upload this folder or its files. The APK download on the release page is for new installations with a separate test certificate.

The program makes no network requests. It verifies the embedded APK, signs it locally using the original certificate and checks the installed version and known APK fingerprint before attempting an in-place update. Android still checks the certificate. There is no uninstall or clear-data operation. On success the program verifies the APK fingerprint and the original install time. The optional save button exports only a signed APK. The program does not replace lost keys.

The Windows binary has no Authenticode certificate. GitHub Actions builds it from these files. The verification harness uses a disposable certificate, checks the Android signature with apksigner, and exercises eight simulated ADB outcomes. Those checks do not replace testing on the original phone.
