# Prayer Journal (Android)

A private prayer log: add people and needs, tap "I prayed" to keep count, mark prayers answered with the testimony, and pray King James Version scriptures matched to each request. Everything is stored on the phone; use Backup to keep a copy.

## Getting the APK
Every push to `main` runs the **Build APK** workflow (Actions tab). When it finishes, open **Releases**, download `PrayerJournal.apk` on your phone and open it (allow "Install unknown apps" for your browser the first time). Later builds install as updates and keep your prayers.

## Changing the app
The app's screen is `app/src/main/assets/index.html`. Edit it and push; a new APK is built automatically.

Signing key: `app/prayer.jks` keeps updates installable over earlier versions. Keep this repository private.
