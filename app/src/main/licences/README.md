# Licence texts shipped in the app

`Apache-2.0.txt` is the Apache License, Version 2.0, terms and conditions. The
libraries compiled into the APK are under it (OkHttp and Okio, the Kotlin
standard library, kotlinx.serialization and kotlinx.coroutines, AndroidX and
Jetpack Compose), and its section 4 asks that anyone given the work be given a
copy of the licence. An APK is such a copy of the work, and the build does not
carry the libraries' own `META-INF` licence files into it.

The text the app shows is `APACHE_LICENCE` in `ui/ApacheLicence.kt`. It is held
as a string, as the other licences are, and `CreditsTest` compares it with this
file so the two cannot drift.
